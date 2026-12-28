/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

import android.media.AudioFormat
import android.media.MediaCodecInfo
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.server.echo.SafeFarAligner
import com.baba.callvault.server.speakers.SpeakerTurnCodec
import com.baba.callvault.server.speakers.SpeakerTurnDetector
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.PcmDownmix
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Records BOTH sides of a VoIP call (WhatsApp / Signal / Telegram / …), which the telephony capture
 * paths cannot reach because there is no carrier call involved.
 *
 * Two independent streams are combined:
 *  - **far party** — [VoipAudioPolicy]'s loopback-render sink, a duplicate of the remote voice the app
 *    is rendering. The policy must already be armed (see that class); the sink may be created after
 *    the call has started.
 *  - **near party** — a plain `MIC` capture. The source matters: `VOICE_COMMUNICATION` is zero-filled
 *    for the whole call, because the in-call policy silences a record client that cannot bypass it and
 *    that source is the very one the VoIP app itself holds. `MIC` is not silenced, and the VoIP app
 *    keeps working alongside it.
 *
 * The two are interleaved to stereo — LEFT near, RIGHT far — and then downmixed to mono for the
 * encoder, matching what [DirectAudioRecorderSession] does for a stereo carrier capture, so recordings
 * from both paths sound alike. With stereo output on (#74) the interleaved buffer is encoded as is, at
 * [StereoBitRate]'s floor: left is you, right is them.
 *
 * Because the streams are separate free-running `AudioRecord`s, the muxer pairs them by the real
 * time their audio was captured ([SlotPairer]): the file is a run of 20 ms slots, each side fills
 * the slot its chunk belongs to, silence fills a gap, and neither side can push the other along.
 * Until 2.4.2 it paired BY ARRIVAL — one chunk from each queue per loop — which consumed the far
 * queue at the near side's pace; on a Galaxy S21 Ultra where the mic was re-taken 155 times in two
 * minutes (issue #41) the far party ended 6.4 s late. [VoipSyncLedger] measures the offset and
 * counts every loss (docs/dev-notes/2026-09-22-voip-sync-instrumentation.md).
 */
internal class VoipCaptureSession(
    private val codec: ScrcpyAudioCodec,
    private val bitRate: Int,
    /** The daemon's received fd copy. The muxer writes through it; [stop] closes it after finalising. */
    private val outFd: ParcelFileDescriptor,
    /** The user asked to keep each side on its own channel (#74); mono when the encoder cannot. */
    private val keepStereo: Boolean = false,
    /** The AAC sample journal (G02-E §2b); None for Opus, an old app or no journal file. */
    private val journal: com.baba.callvault.media.journal.JournalSink = com.baba.callvault.media.journal.JournalSink.None,
    /** Reads the audio service without a Context; the two seams below default to it. */
    audioReader: SystemAudioReader = SystemAudioReader(),
    /** Whether the system mic mute is on, null when unreadable. A seam for tests. */
    muteReader: () -> Boolean? = audioReader::microphoneMuted,
    /** The audio mode, null when unreadable; a seam for tests. */
    modeReader: () -> Int? = audioReader::mode,
    /** This capture's number in the recorder, carried by its finish line (BabApps #432). */
    private val finishId: Long = 0L,
    /** Where the copy of the call's opening goes when the capture ends (BabApps #698). */
    private val openingHold: com.baba.callvault.server.echo.OpeningHold? = null,
) : RecordingSession {

    /** What [openingHold] can offer for this call (see OpeningLine); "" until the capture loop ends. */
    @Volatile private var openingLine: String = ""

    /** When each side's read failed for good, in ms from the start (-1 never): the per-side read faults of §2d. */
    @Volatile private var nearFailedAtMs = -1L
    @Volatile private var farFailedAtMs = -1L

    /** The per-side read-fault line, set as the capture loop ends; "" when neither side failed. */
    @Volatile private var readFaultsLine: String = ""

    /** How the capture thread ended the file (BabApps #432, §2d); null while it is still finishing. */
    @Volatile private var finishEnd: com.baba.callvault.server.encoder.EncoderPump.End? = null

    override fun finishLine(): String {
        val end = finishEnd ?: return com.baba.callvault.server.encoder.FinishLine.line(finishId, com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED, null, null)
        return com.baba.callvault.server.encoder.FinishLine.line(finishId, end.state, end.muxStopOk, end.eosReached)
    }

    /** Channels actually encoded. Settled in [startInternal] before the mux thread starts. */
    @Volatile private var encodeChannels = StereoBitRate.MONO

    private val stopRequested = AtomicBoolean(false)

    /**
     * Whether the FAR party was ever actually audible. An app can opt out of capture, and some OEM builds do not attach the call to our mix; both give
     * perfect digital silence on the far side. A policy read needs a Context (which poisons the capture's attribution, see VoipAudioPolicy), so the OUTCOME is judged.
     */
    @Volatile var farPartyHeard: Boolean = false
        private set

    /** Speaker turns for this capture, encoded; empty until the loop finishes. */
    @Volatile private var speakerTurnsEncoded: String = ""

    override fun speakerTurns(): String = speakerTurnsEncoded

    /** The sync summary of the finished capture, for the app's log; empty until the loop ends. */
    @Volatile private var syncSummary: String = ""

    /**
     * What went wrong inside the capture (review C38): a side that stopped reading, or the capture thread dying. One line
     * each, in the order they happened. Empty on a clean call.
     */
    private val faultLines = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** Says a fault where the app will read it: the capture health, and the always-on summary an app call carries. */
    private fun reportFault(line: String) {
        faultLines.add(line)
        AppLogger.w(TAG, line)
        runCatching { CaptureRecoveryLog.current.note("capture fault", line) }
    }

    /**
     * What each side sounded like, near on channel 0 and far on channel 1, per 100 ms window (BabApps #432, round 2): the same
     * record the carrier capture sends, so an app call is judged by the same verdict. Published when the capture loop ends.
     */
    @Volatile private var captureLevelsLine: String = ""

    override fun captureDiagnostics(): String =
        (listOf(syncSummary) + faultLines + listOf(captureLevelsLine, GuardEvidence.pick(contentionEvidence, giveUpEvidence), guardKit.hold.diagnostics(), A11yHold.takeStartupNote(), muteWatch.diagnostics(retakesAvoided = quietStreak.avoided), nearCapture.endNote, nearCapture.retakeSkipNote(), quietStreak.diagnostics(), readFaultsLine, openingLine, finishLine())).filter { it.isNotBlank() }.joinToString("\n")

    /**
     * Review N30: the first time the call app's own capture was found silenced right after our mic re-take, as the
     * line [MicYield.evidenceLine] builds. Rides on the capture health to the app's always-on log. Empty when it never happened.
     */
    @Volatile private var contentionEvidence: String = ""

    /** Set when the (default-off) yield took effect: the near mic is released and the capture loop ends. */
    private val yielded = AtomicBoolean(false)
    private val contentionBudget = MicContentionBudget()

    /** Audit #3: whether the call app's own capture is live, read off the capture thread when a stale mute is suspected. */
    private val callAppLiveProbe = CallAppLiveProbe(run = { r -> Thread(r, "cv-callapp-live").apply { isDaemon = true }.start() }, read = {
        val uid = callUidNow()
        // #545 S1-M4: the binder first, the dump only when it cannot say; unknown without a uid or a reading, false when the call app has no live capture.
        CallAppSilence.liveNotSilenced(uid, { VoipCallCandidatesReads.callAppCaptures() }, { VoipAppIdentity.readAudioDump() })
    })
    @Volatile private var callAppUid = VoipAppIdentity.UID_UNKNOWN

    /** The call app's uid for the guard: resolved once with the contention check's budget; UID_UNKNOWN means the guard cannot act (never guessed). */
    private fun callUidNow(): Int {
        if (callAppUid == VoipAppIdentity.UID_UNKNOWN && contentionBudget.mayResolveUid()) {
            callAppUid = VoipAppIdentity.currentVoiceCommUid()
            contentionBudget.uidResolved(callAppUid != VoipAppIdentity.UID_UNKNOWN)
        }
        return callAppUid
    }

    private val ledger = VoipSyncLedger(SAMPLE_RATE, CHUNK_FRAMES)

    /**
     * The near feeder's quiet-mic streak and the system mic-mute watch it consults. Fields, not feeder locals, so the
     * always-on diagnostics can report what the mute spared. Read without a Context ([SystemAudioReader]).
     */
    private val quietStreak = QuietMicStreak(SILENT_CHUNKS_BEFORE_RETAKE)
    private val muteWatch = MicMuteWatch(muteReader)
    private val callModeWatch = CallModeWatch(modeReader)

    /** The monotonic moment the two records were started; the wall clock of every sync line. */
    @Volatile private var startedNanos = 0L

    /** A chunk of one side with the real time its audio was captured (see [VoipSyncLedger]). */
    private class Chunk(val bytes: ByteArray, val contentNanos: Long)

    /**
     * The two live records, each behind a [RecordSlot]: every swap and take-out goes through it, so a record opened by a
     * re-take or a resume that races stop / suspend / yield is released instead of left started (review C120).
     */
    private val farSlot = RecordSlot<AudioRecord> { releaseRecord(it) }
    private val nearSlot = RecordSlot<AudioRecord> { releaseRecord(it) }
    private var farRecord: AudioRecord?
        get() = farSlot.current
        set(value) { farSlot.current = value }
    private var nearRecord: AudioRecord?
        get() = nearSlot.current
        set(value) { nearSlot.current = value }

    /** Stops, then releases (two independent steps); returns release's failure for the audit, if any. */
    private fun releaseRecord(record: AudioRecord): Throwable? = RecordRelease.run({ record.stop() }, { record.release() })

    /** False once the capture is ending or giving the mic up; a record opened after that must not be kept. */
    private fun mayHoldRecords() = !stopRequested.get() && !suspended.get() && !yielded.get()

    /** The debug hooks of the re-take gate (G03 §5.3, run D10); [DebugFaults.NONE] in a release build. Read once per capture. */
    private val retakeFaults = DebugFaults.current()

    /** Whether another app captures right now, read when a full quiet streak asks for a re-take (§5.3). */
    private val otherCaptureProbe = OtherCaptures.Probe(others = {
        VoipCallCandidatesReads.otherCaptures(OtherCaptures.READ_CAP_MS, retakeFaults.text(DebugFaults.Fault.VOIP_CALLAPP_CAPTURE), OtherCaptures.targetUid(guardKit.hold.path, callAppUid))
    })

    /** #522: the accessibility-uid list hold and the safety guard of this call. */
    private val a11yWorker = A11yWorker()
    private val guardKit: NearGuardKit = NearGuardKit(
        A11yHold(post = { delay, job -> a11yWorker.post(delay, job) }, marker = A11yMarkerFile, ownUid = android.os.Process.myUid(), shellPermissions = { A11yPermissions.read(android.os.Process.myUid()) }, a11ySet = A11yWatchReal::enabledUids, deathWatch = A11yWatchReal::watchAudioServer), { VoipCallCandidatesReads.liveCaptures(OtherCaptures.READ_CAP_MS) }, ::callUidNow,
        { muteWatch.readNow() }, ::releaseNearNow, ::reopenNear, ::giveUpNear, { (System.nanoTime() - startedNanos) / 1_000_000L }, { callAppUid != VoipAppIdentity.UID_UNKNOWN }, ::mayHoldRecords, { nearSlot.current != null }, { FlingerTracks.snapshot(it, { startedNanos }, guardKit.hold::recordDiag) }, { VoipCallCandidatesReads.callAppDevice(it, OtherCaptures.READ_CAP_MS) },
    )

    private val nearCapture = NearCapture(
        nearSlot, quietStreak, muteWatch, callModeWatch, ::mayHoldRecords,
        { releaseRecord(it) }, { AppLogger.i(TAG, it.render()) }, { AppLogger.w(TAG, it.render()) },
        { runCatching { HostAudioRecord.start("VoIP mic re-take", it) }.exceptionOrNull() },
        otherCaptures = otherCaptureProbe::reading, a11y = guardKit.hold, cachedOthers = { guardKit.cachedOthers((System.nanoTime() - startedNanos) / 1_000_000L, android.os.Process.myUid(), OtherCaptures.targetUid(guardKit.hold.path, callAppUid)) },
    )

    /** The feeder threads, kept so [stop] can wait for them to leave their read before the records are released. */
    @Volatile private var feeders: List<Thread> = emptyList()

    /** Whether [VoipCaptureDiagnostics.recordStatus] has been logged for this call. */
    private var recordStatusLogged = false
    @Volatile private var encoder: MediaCodec? = null
    @Volatile private var muxer: MediaMuxer? = null
    @Volatile private var muxThread: Thread? = null

    /**
     * Creates and configures the encoder for [channels].
     *
     * Mono is exactly what this path always did: one configure at the user's rate. Stereo (#74) goes
     * through [StereoEncoder], which clamps and retries at the stereo floor; if that fails too, the
     * caller records mono instead.
     */
    private fun openEncoder(mime: String, channels: Int): MediaCodec =
        // One opener for every path (BabApps #432, #266): clamp, by-name create, retry at the codec's own rate.
        com.baba.callvault.server.encoder.EncoderOpener.open(mime, SAMPLE_RATE, channels, codec, bitRate, MAX_INPUT_SIZE) { AppLogger.w(TAG, it) }

    override fun start() {
        try {
            startInternal()
        } catch (t: Throwable) {
            // Release our own resources but do NOT close outFd — the caller still owns it.
            cleanupPartial()
            throw t
        }
    }

    private fun startInternal() {
        guardKit.hold.begin() // the list first, the captures after: our start is the record event that makes Android recalculate (#522)
        val far = VoipAudioPolicy.createSink()
            ?: throw IllegalStateException("VoIP far-party sink unavailable (policy not armed?)")
        farRecord = far
        // Audited like the near capture. This was missed when the ledger was added, so half of what a
        // VoIP call opens was invisible to it: stop() released `farAuditId` without anything ever
        // having opened it, and assertNoneLive could report "no capture left open" while the far
        // record was still held.
        farAuditId = CaptureAudit.opened("VoIP far capture (policy submix)")

        val near = newNearRecord() ?: throw IllegalStateException("VoIP mic capture failed to initialise")
        nearRecord = near
        nearAuditId.set(CaptureAudit.opened("VoIP near capture (MIC)"))

        val mime = when (codec) {
            ScrcpyAudioCodec.OPUS -> MediaFormat.MIMETYPE_AUDIO_OPUS
            ScrcpyAudioCodec.AAC -> MediaFormat.MIMETYPE_AUDIO_AAC
        }
        // Both sides are always captured separately here, so stereo needs only the encoder's consent.
        var channels = StereoBitRate.encodeChannels(keepStereo, StereoBitRate.STEREO) {
            EncoderLimits.supportsFormat(mime, SAMPLE_RATE, StereoBitRate.STEREO)
        }
        if (keepStereo && channels == StereoBitRate.MONO) {
            AppLogger.w(TAG, "Stereo output asked for but this encoder cannot take two channels; recording mono")
        }
        val enc = runCatching { openEncoder(mime, channels) }.getOrElse { refused ->
            // A stereo configure the device declines must not cost the call: record it mono instead.
            if (channels == StereoBitRate.MONO) throw refused
            AppLogger.w(TAG, "Stereo encode refused (${refused.message}); recording mono instead")
            channels = StereoBitRate.MONO
            openEncoder(mime, channels)
        }
        encodeChannels = channels
        encoder = enc

        // Muxer last: everything riskier has succeeded, so the output fd is only consumed now.
        val mux = MediaMuxer(outFd.fileDescriptor, codec.outputFormat)
        muxer = mux

        enc.start()
        startedNanos = System.nanoTime()
        // One look at the audio mode now, so the call mode this capture began in is latched (see CallModeWatch).
        callModeWatch.sample(0)
        if (muteWatch.sample(0)) AppLogger.w(TAG, "VoIP mic already muted at capture start (suspect: a stale mute); no re-take for zeros unless Android says the record is silenced")
        HostAudioRecord.start("VoIP far", far)
        HostAudioRecord.start("VoIP near", near)
        guardKit.near.soon(0)
        a11yWorker.every(GUARD_POLL_MS) { guardKit.tickOnWorker((System.nanoTime() - startedNanos) / 1_000_000L, { VoipCaptureDiagnostics.routeOf(nearSlot.current) }) { nearSlot.current?.activeRecordingConfiguration?.isClientSilenced } }
        // #412 G7: one look, once per call, at whether Android already silenced the mic record it just handed us (an unread answer says nothing).
        if (runCatching { near.activeRecordingConfiguration?.isClientSilenced }.getOrNull() == true) {
            muteWatch.noteStaleVerdict(com.baba.callvault.utils.safelog.templates.VoipLines.RT_NEAR_SILENCED_AT_START.text)
        }
        AppLogger.i(TAG, "VoIP capture started: codec=${codec.cliKey} rate=$SAMPLE_RATE bitRate=$bitRate encodeCh=$encodeChannels")
        AppLogger.i(
            TAG,
            "VoIP sync start: near buf=${near.bufferSizeInFrames} frames far buf=${far.bufferSizeInFrames} frames " +
                "chunk=$CHUNK_FRAMES frames grace=${SlotPairer.GRACE_NANOS / 1_000_000L}ms queue=$QUEUE_CHUNKS; " +
                "sdk=${android.os.Build.VERSION.SDK_INT} ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
        )

        val pump = com.baba.callvault.server.encoder.EncoderPump(com.baba.callvault.server.encoder.MediaEncoderIo(enc, mux, journal))
        muxThread = Thread {
            runCatching { captureLoop(pump) }
                .onFailure {
                    AppLogger.w(TAG, "VoIP capture loop ended: ${it.message}")
                    // The class and place only (a message holds paths and names); the debug log above keeps the message.
                    reportFault(CaptureFaultLines.threadFailed("VoIP capture loop", com.baba.callvault.utils.safelog.FailureText.describe(it)))
                }
            // The file is finished on this thread (BabApps #432, §2d): EOS and its drain (bounded), codec and muxer stop
            // (the trailer) and release, then the descriptor. stop() never touches them under a live writer.
            val end = runCatching { pump.finish() }.getOrElse { com.baba.callvault.server.encoder.EncoderPump.End(false, false, pump.isWedged) }
            runCatching { outFd.close() }
            if (!end.confirmed) reportFault("VoIP capture finish: eos=${end.eosReached} mux=${if (end.muxStopOk) "ok" else "threw"} wedged=${end.wedged}")
            finishEnd = end
        }.apply { isDaemon = true; name = "voip-capture" }.also { it.start() }
    }

    /**
     * Pairs one chunk from each direction, downmixes to mono and drives the encoder. Each side is read
     * on its own thread so a slow or silent one cannot stall the other.
     */
    /** A fresh MIC record, or null if it will not initialise. Shared by start and resume. */
    @Suppress("MissingPermission")
    private fun newNearRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            AppLogger.w(TAG, "VoIP mic minBufferSize=$minBuf")
            return null
        }
        // Through the host's one AudioRecord opener: on vivo the public constructor crashes in this process,
        // and swallowing that is how app calls kept failing on 2.4.3 with no reason in the log.
        val rec = HostAudioRecord.open(
            "VoIP mic", MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, minBuf * BUFFER_FACTOR,
        )
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec?.release() }
            return null
        }
        return rec
    }

    /** Set from the app while a recording is in flight; see [captureLoop] for what it does. */
    private val pauseRequested = AtomicBoolean(false)

    /**
     * Set while the recording is held open across a carrier call.
     *
     * Different from [pauseRequested] in the one way that matters: a pause keeps the microphone, a
     * suspend gives it up. It has to. A second voice AudioRecord open during a carrier recording
     * silently drops the user's own side of the phone call — proven by A/B test, invisible in the
     * logs and in the waveform — so holding our mic through a carrier call would trade a split app
     * recording for a half-broken phone recording.
     *
     * The encoder, muxer and output file stay open throughout, which is what lets the app call
     * continue into the SAME file when the phone call is over.
     */
    private val suspended = AtomicBoolean(false)

    /** How long a feeder waits between checks while the capture is suspended. */
    private val SUSPEND_POLL_MS = 100L

    /**
     * Releases or re-acquires the capture, keeping the output file open either way.
     *
     * Re-acquiring is not new machinery: [retakeMic] already replaces a live MIC record mid-recording
     * on One UI and has been measured recovering audio a platform silencing had lost. This uses the
     * same move for a different reason.
     */
    fun setSuspended(on: Boolean) {
        if (!suspended.compareAndSet(!on, on)) return
        if (on) {
            AppLogger.i(TAG, "VoIP capture suspended for a carrier call — releasing the mic, keeping the file")
            val near = nearSlot.take()
            near?.let(::releaseRecord)
            if (near != null) {
                // Zeroed by the same getAndSet, or stop() releases this same id a second time and the audit logs a
                // misleading "already released, or never registered" line — in the exact record a
                // stuck-microphone report is read from.
                CaptureAudit.released(nearAuditId.getAndSet(0))
            }
            farSlot.take()?.let(::releaseRecord)
        } else {
            // The submix first: it is the one that can fail for a reason worth logging distinctly —
            // the policy is unarmed — while the mic failing is almost always another app holding it.
            val far = VoipAudioPolicy.createSink()
            if (far == null) {
                AppLogger.w(TAG, "Could not re-open the far-party sink on resume; the rest of this call is near-side only")
            } else {
                // Started BEFORE it is installed: the far feeder reads whatever the slot holds, and an unstarted record
                // fails its read, which ends that side for the rest of the call. Rejected (and released) when a stop or
                // a new suspend got here first; a start that fails is released, not left for the feeder to trip over.
                val started = runCatching { HostAudioRecord.start("VoIP far (resume)", far) }.isSuccess
                if (!started) {
                    releaseRecord(far)
                    AppLogger.w(TAG, "Could not start the far-party sink on resume; the rest of this call is near-side only")
                } else if (!farSlot.install(far, ::mayHoldRecords)) {
                    noteFreshReleased("resume (far)")
                }
            }
            val near = newNearRecord()
            if (near == null) {
                AppLogger.w(TAG, "Could not re-take the mic on resume; the rest of this call is far-side only")
            } else {
                val started = runCatching { HostAudioRecord.start("VoIP near (resume)", near) }.isSuccess
                if (!started) {
                    releaseRecord(near)
                    AppLogger.w(TAG, "Could not start the mic on resume; the rest of this call is far-side only")
                } else {
                    // The audit id moves under the slot's lock, with the swap.
                    val swap = nearSlot.swap(near, ::mayHoldRecords) {
                        nearAuditId.set(CaptureAudit.opened("VoIP near capture (MIC, resumed)"))
                    }
                    if (!swap.accepted) noteFreshReleased("resume")
                    swap.previous?.let(::releaseRecord)
                }
            }
            AppLogger.i(TAG, "VoIP capture resumed into the same file (near=${near != null} far=${far != null})")
        }
    }

    /**
     * Whether the capture was ever paused (by the user or an answer hold); says how to read a silent far party. Set
     * only after [pauseRequested] (review N20), so an encode that read it true before its pause check knows the
     * pause had already begun: a chunk it then encodes comes after a resume, never from before the hold.
     */
    @Volatile private var pauseSeen = false

    /** Pauses or resumes the encode. Safe to call when nothing is recording; it simply arms the flag. */
    fun setPaused(paused: Boolean) {
        pauseRequested.set(paused)
        if (paused) pauseSeen = true
        AppLogger.i(TAG, "VoIP capture ${if (paused) "paused" else "resumed"} by the user")
    }

    private fun captureLoop(pump: com.baba.callvault.server.encoder.EncoderPump) {
        val qNear: BlockingQueue<Chunk> = ArrayBlockingQueue(QUEUE_CHUNKS)
        val qFar: BlockingQueue<Chunk> = ArrayBlockingQueue(QUEUE_CHUNKS)
        val readers = listOf(feeder(qNear, ledger.near), feeder(qFar, ledger.far))
        feeders = readers
        readers.forEach { it.start() }
        val peaks = SidePeaks(SAMPLE_RATE)
        // Per window, per side, before anything is mixed down: what the verdict reads (near = channel 0, far = channel 1).
        val levelMeter = CaptureLevelMeter(2, SAMPLE_RATE)
        // The loudest sample of each side in the first second of audio (BabApps item 108): said once, in the
        // capture health line, so a report shows whether both sides were there from the start.
        var nextSnapshotFrames = SNAPSHOT_FRAMES

        val silence = ByteArray(CHUNK_BYTES)
        val stereo = ByteArray(CHUNK_BYTES * 2)
        // Speaker turns, from the same interleaved buffer the encoder's downmix is about to flatten.
        // This path built L=near/R=far all along and then threw the separation away — so app calls
        // arrived with no speaker labels at all, while carrier calls had them, for no reason anyone
        // had decided. Here the two sides are known exactly rather than inferred: near is the user.
        val speakers = SpeakerTurnDetector(SAMPLE_RATE)
        // Lines the far side up with its copy leaking back into the mic, so the mix has one far voice
        // instead of two 60-76 ms apart (the echo report, OnePlus A17). No leak = far side untouched.
        val farAligner = SafeFarAligner(CHUNK_BYTES) { AppLogger.i(TAG, it.render()) }
        val opening = com.baba.callvault.server.echo.OpeningWindow()
        val mono = ByteArray(CHUNK_BYTES)
        var totalFrames = 0L
        // Frames encoded after the first pause (review N20): zero with a pause means held to the end. Encode thread only.
        var framesAfterResume = 0L
        var substituted = 0L
        // The file is a run of slots of real time — see SlotPairer for why arrival order is not.
        val pairer = SlotPairer(CHUNK_NANOS)
        var slotNanos = -1L

        try {
            while (!stopRequested.get() && !yielded.get()) {
                if (slotNanos < 0) {
                    // Anchor on the earlier first capture, waiting briefly for the other side so a
                    // slow start is padded at the head rather than the file starting without it.
                    val n = qNear.peek()
                    val f = qFar.peek()
                    val waited = System.nanoTime() - startedNanos
                    if ((n == null || f == null) && waited < ANCHOR_WAIT_NANOS) { Thread.sleep(SLOT_POLL_MS); continue }
                    if (n == null && f == null) { Thread.sleep(SLOT_POLL_MS); continue }
                    slotNanos = pairer.anchor(n?.contentNanos, f?.contentNanos)
                    AppLogger.i(TAG, "VoIP sync: file anchored ${(slotNanos - startedNanos) / 1_000_000L}ms after start (near=${n != null} far=${f != null})")
                }
                // Not before the slot's audio has had time to be read; a burst of due slots after
                // an encoder stall is written back to back, so the file never falls behind for long.
                if (!pairer.due(slotNanos, System.nanoTime())) { Thread.sleep(SLOT_POLL_MS); continue }
                val nearChunk = takeForSlot(qNear, slotNanos, pairer, ledger.near)
                val farChunk = takeForSlot(qFar, slotNanos, pairer, ledger.far)
                slotNanos += CHUNK_NANOS
                val n = nearChunk?.bytes ?: silence.also { substituted++ }
                val f = farChunk?.bytes ?: silence
                ledger.paired(nearChunk?.contentNanos, farChunk?.contentNanos)
                // Paused: the chunks were read above and are now dropped. The AudioRecords and the
                // feeder threads are untouched — capture itself does not change shape when a user
                // pauses — but nothing reaches the encoder, the speaker detector or the frame count,
                // so the paused stretch is simply absent from the file. Same result as the carrier
                // path, reached without going anywhere near the microphone.
                // Read before the pause check (review N20): see pauseSeen for why the order matters.
                val afterAPause = pauseSeen
                if (pauseRequested.get() || suspended.get()) continue
                val fMix = farAligner.align(n, f)
                var o = 0
                for (i in 0 until CHUNK_BYTES step 2) {
                    stereo[o] = n[i]; stereo[o + 1] = n[i + 1]          // L = near
                    stereo[o + 2] = fMix[i]; stereo[o + 3] = fMix[i + 1] // R = far, lined up
                    o += 4
                }
                peaks.accept(n, f, fMix, totalFrames)
                runCatching { levelMeter.accept(stereo, stereo.size) }
                    .onFailure { AppLogger.w(TAG, "Level measurement failed; continuing without it: ${it.message}") }
                // A silenced mix is EXACTLY zero, so any real signal clears the threshold easily; the
                // margin only guards against dither. Measured on the raw far samples, as always.
                if (peaks.heard) farPartyHeard = true
                // Mono for the encoder, so the whole bitrate goes to one channel — the same reasoning
                // as the carrier path, where encoding stereo starved the far party.
                // Before the downmix, which is the only moment the two directions still exist
                // separately. Never allowed to break the recording: a diagnostic that costs a call
                // would be a bad trade.
                runCatching { speakers.accept(stereo, stereo.size) }
                    .onFailure { AppLogger.w(TAG, "Speaker turn detection failed: ${it.message}") }

                // Stereo output (#74) keeps L=near/R=far as built; otherwise mix to mono as always.
                val (buf, len) = if (encodeChannels == StereoBitRate.STEREO) {
                    stereo to stereo.size
                } else {
                    mono to PcmDownmix.stereoToMono(stereo, stereo.size, mono)
                }

                // Bounded (BabApps #432, #205): a codec that frees no input buffer for EncoderPump.FEED_WEDGE_MS is wedged, and
                // later slots are dropped and counted instead of spinning this thread forever.
                val fed = pump.feed(buf, len, totalFrames * 1_000_000L / SAMPLE_RATE)
                opening.fed(fed, n, fMix, farAligner.liveDelayFrames)
                if (fed == com.baba.callvault.server.encoder.EncoderPump.Feed.WEDGED && pump.droppedChunks == 1L) {
                    reportFault("VoIP encoder wedged: it took no input for ${com.baba.callvault.server.encoder.EncoderPump.FEED_WEDGE_MS} ms")
                }
                if (fed != com.baba.callvault.server.encoder.EncoderPump.Feed.QUEUED && fed != com.baba.callvault.server.encoder.EncoderPump.Feed.RECOVERED) continue
                // 2 bytes per sample per channel; stereo output must count frames, not samples.
                val chunkFrames = len / (2 * encodeChannels)
                totalFrames += chunkFrames
                if (afterAPause) framesAfterResume += chunkFrames
                if (totalFrames >= nextSnapshotFrames) {
                    nextSnapshotFrames += SNAPSHOT_FRAMES
                    // The peaks say whether a side was silent while the counters say it was late;
                    // an all-zero near side with no re-take is a silencing the re-take missed.
                    val win = peaks.takeWindow()
                    AppLogger.i(
                        TAG,
                        ledger.snapshot(totalFrames, System.nanoTime() - startedNanos, qNear.size, qFar.size) +
                            " peak near=${win.near} far=${win.far} farActive=${win.farActivePercent}%",
                    )
                    // Once per call, at the first snapshot: what Android itself says about each record —
                    // silenced by the platform, and the device it is really routed to. A far side that reads
                    // pure zeros while "not silenced" and routed to the right submix is being zeroed below the
                    // framework (vivo V2507A, 2026-09-28).
                    if (!recordStatusLogged) {
                        recordStatusLogged = true
                        AppLogger.i(TAG, "VoIP record status: far{${VoipCaptureDiagnostics.recordStatus(farRecord)}} near{${VoipCaptureDiagnostics.recordStatus(nearRecord)}}")
                        AppLogger.i(TAG, "VoIP vendor audio lists: ${VoipCaptureDiagnostics.vendorAudioLists()}")
                    }
                }
            }

            openingLine = openingHold?.handOver(finishId, opening, farAligner::settledAtEnd, codec, bitRate, encodeChannels).orEmpty()
            captureLevelsLine = runCatching { CaptureLevels.wireText(levelMeter.levels().copy(encodeChannels = encodeChannels)) }.getOrDefault("")
            readFaultsLine = VoipReadFaults.line(nearFailedAtMs, farFailedAtMs, (System.nanoTime() - startedNanos) / 1_000_000L).orEmpty()
            AppLogger.i(TAG, "VoIP capture finished: ${totalFrames / SAMPLE_RATE}s, $substituted silence-filled chunks, farPartyHeard=$farPartyHeard")
            syncSummary = ledger.summary(totalFrames, System.nanoTime() - startedNanos) +
                " firstSecondPeak near=${peaks.firstSecondNear} far=${peaks.firstSecondFar} nearSpeechMs=${peaks.nearSpeechMs}"
            AppLogger.i(TAG, syncSummary)
            FarAudibilityLine.atEnd(farPartyHeard, totalFrames, pauseSeen, framesAfterResume)?.let {
                if (it.warn) AppLogger.w(TAG, it.text) else AppLogger.i(TAG, it.text)
            }
        } finally {
            readers.forEach { it.interrupt() }
            if (openingLine.isEmpty()) openingLine = com.baba.callvault.server.echo.OpeningLine.off(com.baba.callvault.server.echo.OpeningLine.Off.LOOP)
            // In the finally, so a capture that ends by exception still yields whatever turns it saw.
            runCatching { speakerTurnsEncoded = SpeakerTurnCodec.encode(speakers.finish()) }
                .onFailure { AppLogger.w(TAG, "Could not encode VoIP speaker turns: ${it.message}") }
        }
    }

    /**
     * The chunk of [q] that belongs to the slot at [slotNanos], or null for silence there. Chunks
     * older than the slot are discarded on the way: their moment has already been written.
     */
    private fun takeForSlot(q: BlockingQueue<Chunk>, slotNanos: Long, pairer: SlotPairer, side: VoipSyncLedger.Side): Chunk? {
        while (true) {
            when (pairer.classify(slotNanos, q.peek()?.contentNanos)) {
                SlotPairer.Take.TAKE -> return q.poll()
                SlotPairer.Take.SILENCE -> { side.substituted(); return null }
                SlotPairer.Take.DISCARD -> { q.poll(); side.discarded() }
            }
        }
    }

    /**
     * Reads whole chunks from one direction into its queue; drops rather than blocks if the muxer lags.
     *
     * Each chunk is stamped with the real time its audio was captured: the HAL's own fix
     * (`getTimestamp`, refreshed every [TIMESTAMP_EVERY_CHUNKS]) applied to the chunk's frame index,
     * or the read moment where the device gives no fix. That stamp is what [VoipSyncLedger] measures
     * the two sides' offset from.
     */
    private fun feeder(q: BlockingQueue<Chunk>, side: VoipSyncLedger.Side) = Thread {
        val tag = side.name
        val buf = ByteArray(CHUNK_BYTES)
        var current: AudioRecord? = null
        var frameIndex = 0L
        var firstReadLogged = false
        val ts = android.media.AudioTimestamp()
        while (!stopRequested.get()) {
            // Read the record from the field on every pass rather than holding the one we started
            // with. A suspend releases it and a resume installs a different one, and a thread
            // clutching the original would be reading a released object.
            val record = if (tag == "near") nearRecord else farRecord
            if (record !== current) {
                // A fresh record numbers its frames from zero and carries its own HAL clock.
                current = record
                frameIndex = 0L
                side.newRecord()
            }
            if (record == null || suspended.get() || yielded.get() || guardKit.hold.feederWaits(tag == "near")) {
                // Waiting, not dying. The old feeder ended itself the moment a read failed, which is
                // right for a broken capture and fatal for a suspended one — the thread would be gone
                // by the time the phone call ended and there would be nothing left to resume into.
                try { Thread.sleep(SUSPEND_POLL_MS) } catch (e: InterruptedException) { return@Thread }
                continue
            }
            var off = 0
            var interrupted = false
            while (off < CHUNK_BYTES && !stopRequested.get()) {
                val r = runCatching { record.read(buf, off, CHUNK_BYTES - off) }.getOrDefault(-1)
                if (r <= 0) {
                    // A failed read while suspending is the record being released underneath us, not
                    // a fault. Go back to waiting instead of ending the thread for good.
                    if (suspended.get() || stopRequested.get() || yielded.get() || guardKit.hold.feederWaits(tag == "near")) { interrupted = true; break }
                    // Said in the capture health and the always-on summary, not only at debug level: from here to the end
                    // of the call this side is silence in the file, and a report must be able to say why.
                    val failedAt = (System.nanoTime() - startedNanos) / 1_000_000L
                    if (tag == "near") nearFailedAtMs = failedAt else farFailedAtMs = failedAt
                    reportFault(CaptureFaultLines.voipSideEnded(tag, r, failedAt))
                    return@Thread
                }
                off += r
            }
            if (interrupted) continue
            val readAt = System.nanoTime()
            if (!firstReadLogged) {
                firstReadLogged = true
                AppLogger.i(TAG, "VoIP sync: first $tag chunk ${(readAt - startedNanos) / 1_000_000L}ms after start")
            }
            if (side.needsTimestamp || side.chunksRead % TIMESTAMP_EVERY_CHUNKS == 0L) {
                val ok = runCatching { record.getTimestamp(ts, android.media.AudioTimestamp.TIMEBASE_MONOTONIC) }
                    .getOrDefault(AudioRecord.ERROR)
                if (ok == AudioRecord.SUCCESS) side.timestamp(ts.framePosition, ts.nanoTime)
            }
            val contentNanos = side.contentNanos(frameIndex, readAt)
            frameIndex += CHUNK_FRAMES
            side.read()
            // Re-take the mic when the platform has silenced us (One UI: the most recent starter wins, ours then reads exact zeros; Galaxy S24 FE lost ~6 s of 21 s).
            // Only the NEAR source needs it: the far party comes through the policy submix, outside the mic arbitration. Not while paused (review N20).
            if (tag == "near") {
                val allZero = isAllZero(buf)
                if (allZero) side.zeroChunk()
                val nowMs = (System.nanoTime() - startedNanos) / 1_000_000L
                val retakeStart = System.nanoTime()
                // Asked BEFORE the re-take, of the record that went quiet: did Android silence it, or is this a pause or
                // the call app's mute? Null when the platform will not say. The call app's mute button zeroes the mic
                // without anything being silenced (no re-take); see NearCapture for the order of the checks.
                val outcome = nearCapture.onChunk(
                    record, allZero, pauseRequested.get(), nowMs,
                    isSilenced = {
                        when (val forced = DebugFaults.ownSilenced(retakeFaults)) {
                            is DebugFaults.OwnSilenced.Forced -> forced.value
                            DebugFaults.OwnSilenced.None -> it.activeRecordingConfiguration?.isClientSilenced
                        }
                    },
                    openFresh = ::retakeMic,
                    callAppLive = { callAppLiveProbe.request(); callAppLiveProbe.latest() },
                    forceRetake = guardKit.peekRetakeRequest(nowMs),
                    swapAudit = {
                        // Under the slot's lock, with the swap: a stop or suspend never sees the new record with the old id.
                        CaptureAudit.released(nearAuditId.getAndSet(0))
                        nearAuditId.set(CaptureAudit.opened("VoIP near capture (MIC, re-taken)"))
                    },
                )
                when (outcome.kind) {
                    NearCapture.Kind.RETOOK -> {
                        guardKit.clearRetakeRequest()
                        // The gap is what the near side loses: from the last chunk of the old record
                        // to the fresh one being started. Its first read adds one buffer on top.
                        val gap = System.nanoTime() - retakeStart
                        side.retake(gap, outcome.platformSilenced)
                        AppLogger.i(TAG, "VoIP sync: re-take #${side.retakes} at ${(retakeStart - startedNanos) / 1_000_000L}ms took ${gap / 1_000_000L}ms; ${side.zeroChunks} zero chunks so far (paused ones included); Android says silenced=${outcome.platformSilenced}")
                        guardKit.near.soon(nowMs)
                        checkCallAppAfterRetake(side.retakes)
                    }
                    // Stop, suspend or yield got in while the fresh record was opening: the slot released it, and the
                    // stopper took (and released) the old one.
                    NearCapture.Kind.REJECTED -> noteFreshReleased("re-take")
                    else -> Unit
                }
            }
            if (!q.offer(Chunk(buf.copyOf(), contentNanos))) side.dropped()
        }
    }.apply { isDaemon = true; name = "voip-${side.name}" }

    /**
     * Review N30: after a re-take, asks Android (on its own thread, never the capture's) whether the CALLING app's
     * capture is now silenced, i.e. whether we just muted the user to the other side. The answer is always logged as
     * evidence; it changes nothing (the yield is off: it would end the whole capture, see [MicYield.YIELD_ENABLED]). One check at a time; any failure
     * is logged and leaves the re-take behaviour as it was.
     */
    private fun checkCallAppAfterRetake(retakeNumber: Int) {
        if (!contentionBudget.tryBegin(System.nanoTime() / 1_000_000L)) return
        val worker = Thread {
            try {
                val begun = System.nanoTime()
                Thread.sleep(CONTENTION_SETTLE_MS)
                val uid = callUidNow()
                val ourSession = nearSlot.current?.audioSessionId ?: MicYield.NO_SESSION
                val look = CallAppSilence.look(uid, ourSession, { VoipCallCandidatesReads.callAppCaptures() }, { VoipAppIdentity.readAudioDump() }) // #545 S1-M4: binder first; the dump only when silenced (evidence order) or unreadable
                val checkMs = (System.nanoTime() - begun) / 1_000_000L
                look.settledBy?.let { if (contentionBudget.stateChanged("binder $it")) AppLogger.i(TAG, "VoIP mic contention check after re-take #$retakeNumber: call app uid=$uid src=${look.source} $it (binder, no dump), ${checkMs}ms"); return@Thread }
                val state = look.state
                if (state == null) {
                    val key = "unknown uid=${uid != VoipAppIdentity.UID_UNKNOWN} dump=${look.dumpRead}"
                    if (contentionBudget.stateChanged(key)) AppLogger.i(TAG, "VoIP mic contention check after re-take #$retakeNumber: call app state unknown ($key), ${checkMs}ms")
                    return@Thread
                }
                val key = "${state.pack} src=${state.source} silenced=${state.silenced}"
                if (contentionBudget.stateChanged(key)) AppLogger.i(TAG, "VoIP mic contention check after re-take #$retakeNumber: $key, ${checkMs}ms")
                // The yield is off (see MicYield.YIELD_ENABLED): this only measures. The evidence is logged once per call.
                val action = MicYield.decide(state.silenced)
                if (state.silenced && contentionEvidence.isEmpty()) {
                    // Ordered after our own start: ask again 1-2 s later, the same capture must still be silenced.
                    val confirmed = if (MicYield.isPositiveEvidence(state)) {
                        Thread.sleep(CONTENTION_CONFIRM_MS)
                        val again = VoipAppIdentity.readAudioDump()?.let { MicYield.callAppState(it, uid, ourSession) }
                        MicYield.confirmed(state, again)
                    } else null
                    val at = (System.nanoTime() - startedNanos) / 1_000_000L
                    contentionEvidence = MicYield.evidenceLine(state, at, retakeNumber, checkMs, action, confirmed)
                    AppLogger.w(TAG, contentionEvidence)
                    contentionBudget.evidenceRecorded()
                }
                if (action == MicYield.Action.YIELD) yieldMic()
            } catch (e: InterruptedException) {
                // The capture ended first.
            } catch (t: Throwable) {
                AppLogger.w(TAG, "VoIP mic contention check failed: ${t.message}")
            } finally {
                contentionBudget.end()
            }
        }.apply { isDaemon = true; name = "voip-contention" }
        // Never let a diagnostic cost the capture thread (N30): a refused thread start is logged and the re-take goes on.
        runCatching { worker.start() }.onFailure {
            contentionBudget.end()
            AppLogger.w(TAG, "VoIP mic contention check could not start: ${it.message}")
        }
    }

    /** The app saw an accessibility change during the call (#522): put the list back and, if it was gone, re-take once. False when this call holds no list. */
    fun reassertA11y(apps: Set<Int>?): Boolean = guardKit.hold.isActive.also { if (it) guardKit.hold.onAppChange(apps) }

    /** Takes our near record out of its slot and releases it at once (the guard, the yield). */
    private fun releaseNearNow() {
        val near = nearSlot.take() ?: return
        releaseRecord(near)
        CaptureAudit.released(nearAuditId.getAndSet(0))
    }

    /** The guard's re-open: a fresh near record into the (empty) slot. False when it did not start or the capture is ending. */
    private fun reopenNear(): Boolean {
        val fresh = retakeMic(null) ?: return false
        if (runCatching { HostAudioRecord.start("VoIP near re-open", fresh) }.isFailure) { releaseRecord(fresh); return false }
        val swap = nearSlot.swap(fresh, ::mayHoldRecords) { nearAuditId.set(CaptureAudit.opened("VoIP near capture (MIC, re-opened)")) }
        swap.previous?.let(::releaseRecord)
        return swap.accepted
    }

    /** The guard gave up (the list did not help, or the call app is silenced again): the recording ends as failed, said in the contention evidence the app tells the user from. */
    private fun giveUpNear(uid: Int) {
        // Its own field: a "kept re-taking" line the contention check wrote first can never hide it (the app tells the user from the yielded one).
        giveUpEvidence = GuardEvidence.line(guardKit.giveUpCause, (System.nanoTime() - startedNanos) / 1_000_000L, ledger.near.retakes)
        AppLogger.w(TAG, giveUpEvidence)
        yieldMic()
    }
    @Volatile private var giveUpEvidence: String = ""

    /** The default-off yield: give our mic back for the rest of the call and end the capture loop (stop() still finalises). */
    private fun yieldMic() {
        if (!yielded.compareAndSet(false, true)) return
        releaseNearNow()
        AppLogger.w(TAG, "VoIP capture yielded the mic to the call app; recording ends here (both sides or nothing)")
    }

    private val freshReleased = java.util.concurrent.atomic.AtomicInteger(0)

    /** A record opened by a re-take or a resume was released at once because the capture was stopping or suspended (C120). */
    private fun noteFreshReleased(what: String) {
        val n = freshReleased.incrementAndGet()
        val line = "VoIP $what opened a mic record while the capture was ending; released it at once (#$n)"
        AppLogger.w(TAG, line)
        if (n == 1) reportFault(line)
    }

    /** True when every sample in the chunk is exactly zero — the fingerprint of a silenced capture. */
    private fun isAllZero(buf: ByteArray): Boolean {
        for (b in buf) if (b.toInt() != 0) return false
        return true
    }

    /**
     * Closes the silenced capture and opens a fresh one, which makes us the most recent starter.
     * Returns null (and leaves the old one running) if the new capture cannot be opened, so a failure
     * here degrades to today's behaviour rather than ending the recording.
     */
    private fun retakeMic(@Suppress("UNUSED_PARAMETER") current: AudioRecord?): AudioRecord? {
        // "Went quiet", not "silenced": most re-takes follow a pause, not the platform (2026-09-23 note);
        // the caller logs Android's own answer.
        AppLogger.i(TAG, "near capture went quiet for ${SILENT_CHUNKS_BEFORE_RETAKE} chunks — re-taking the mic")
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        // Already ending: do not open a microphone just to close it again.
        if (!mayHoldRecords()) return null
        val fresh = HostAudioRecord.open(
            "VoIP mic re-take", MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, minBuf * BUFFER_FACTOR,
        )
        if (fresh == null || fresh.state != AudioRecord.STATE_INITIALIZED) {
            AppLogger.w(TAG, "re-take failed to initialise; keeping the silenced capture")
            runCatching { fresh?.release() }
            return null
        }
        // Started by NearCapture (a failed start releases the fresh record and keeps the old one).
        // The record it replaces is released by NearCapture only after the swap was accepted: a stop that got in first
        // took it from the slot and releases it itself.
        return fresh
    }

    /** Ledger ids for the two microphones this session holds. */
    private val nearAuditId = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var farAuditId: Int = 0

    override fun stop() {
        if (!stopRequested.compareAndSet(false, true)) return
        runCatching { openingHold?.callEnded(finishId) } // its opening is kept for a minute from here (BabApps #698)
        val endLook = FlingerTracks.snapshot(A11yWord.CALL_END, { startedNanos }, guardKit.hold::recordDiag); a11yWorker.shutdown() // endLook: started while the tracks are live, on its own thread, NEVER joined (stop gains no latency); shutdown first: no guard reading or act runs against records being released, and none writes give-up evidence for a call that is ending
        runCatching { muxThread?.join(STOP_JOIN_MS) }
        val writerDone = muxThread?.isAlive != true
        // The feeders leave their read (bounded) before the records are released under them, so none of them is
        // mid re-take when the slots are emptied below; a re-take that still gets through is released by its slot.
        val stuck = FeederJoin.joinAll(feeders, FEEDER_JOIN_MS)
        if (stuck > 0) reportFault("VoIP stop: $stuck feeder thread(s) still reading after ${FEEDER_JOIN_MS}ms; releasing the records anyway")
        // stop() and release() are separate steps: a stop() that throws must not skip the release (stuck mic).
        val far = farSlot.take()
        CaptureAudit.released(farAuditId, far?.let(::releaseRecord))
        val near = nearSlot.take()
        CaptureAudit.released(nearAuditId.getAndSet(0), near?.let(::releaseRecord))
        farAuditId = 0
        // The capture thread finishes and closes the file itself (BabApps #432, §2d). One still at it after the join keeps
        // going (bounded by EncoderPump); its finish line says UNFINALISED until it is done. Nothing here touches the encoder,
        // the muxer or the descriptor, so nothing is stopped or released under a live writer.
        if (!writerDone) reportFault("VoIP stop: the capture thread is still finishing the file after ${STOP_JOIN_MS}ms; it finishes on its own")
        encoder = null; muxer = null; endLook?.closeOut({ startedNanos }, guardKit.hold::recordDiag) // never waited for: a look still reading says ONE TRACKS_LATE line
        guardKit.end()
        AppLogger.i(TAG, "VoIP capture stopped: ${finishLine()}")
        CaptureAudit.assertNoneLive("after stopping VoIP capture")
    }

    /**
     * Releases what start() managed to build, leaving [outFd] open for the caller.
     *
     * Stops before releasing, and closes the ledger entries, for the same reason [stop] does. Without
     * the ledger part a start that threw after opening a capture left that id open forever, so the
     * process reported a microphone it was no longer holding — a false alarm in the one report meant
     * to answer whether the microphone is stuck.
     */
    private fun cleanupPartial() {
        farSlot.take()?.let(::releaseRecord)
        if (farAuditId != 0) { CaptureAudit.released(farAuditId); farAuditId = 0 }
        nearSlot.take()?.let(::releaseRecord)
        nearAuditId.getAndSet(0).let { if (it != 0) CaptureAudit.released(it) }
        guardKit.end()
        a11yWorker.shutdown()
        runCatching { encoder?.release() }
        runCatching { muxer?.release() }
        encoder = null; muxer = null
    }

    companion object {
        private const val GUARD_POLL_MS = 250L
        /**
         * Consecutive all-zero chunks before we conclude the platform has silenced us rather than the
         * room simply being quiet. A real mic never returns exact zeros — even silence carries a noise
         * floor — so this only needs to outlast a codec-aligned run of them, not real quiet.
         */
        private const val SILENT_CHUNKS_BEFORE_RETAKE = 15

        /** Time for Android to update the call app's silenced flag after our re-take, before it is read (N30). */
        private const val CONTENTION_SETTLE_MS = 400L

        /** The second dump that must still show the same capture silenced (1-2 s later). */
        private const val CONTENTION_CONFIRM_MS = 1_500L

        private const val TAG = "CV:VoipCapture"
        private const val SAMPLE_RATE = VoipAudioPolicy.SAMPLE_RATE
        private const val BUFFER_FACTOR = 4
        private const val CHUNK_FRAMES = 960                 // 20 ms at 48 kHz
        private const val CHUNK_BYTES = CHUNK_FRAMES * 2     // mono PCM-16
        private const val QUEUE_CHUNKS = 400                 // ~8 s of slack per direction
        private const val CHUNK_NANOS = CHUNK_FRAMES * 1_000_000_000L / SAMPLE_RATE
        /** How long the mux thread sleeps between checks of the slot clock. */
        private const val SLOT_POLL_MS = 5L
        /** How long the file waits for the second side's first chunk before anchoring on the first alone. */
        private const val ANCHOR_WAIT_NANOS = 1_000_000_000L
        /** A sync snapshot every this many file frames — 10 s; 60 lines an hour in the ring. */
        private const val SNAPSHOT_FRAMES = SAMPLE_RATE * 10L
        /** How often a side refreshes its HAL time fix; the fix drifts by nothing in a second. */
        private const val TIMESTAMP_EVERY_CHUNKS = 50L
        private const val MAX_INPUT_SIZE = 16_384
        private const val STOP_JOIN_MS = 3_000L

        /** How long stop() waits for the feeder threads before releasing the records (review C120). */
        private const val FEEDER_JOIN_MS = 500L
        private const val FAR_SILENCE_THRESHOLD = CaptureSilence.SILENCE_PEAK
    }
}
