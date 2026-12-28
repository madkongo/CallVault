/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.integrations.scrcpy.androidAudioSource
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.server.speakers.SpeakerTurnCodec
import com.baba.callvault.server.speakers.SpeakerTurnDetector
import com.baba.callvault.utils.PcmDownmix
import com.baba.callvault.server.encoder.EncoderOpener
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.server.encoder.MediaEncoderIo
import com.baba.callvault.server.encoder.StopBudget
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * FAST capture pipeline: a direct `AudioRecord` → `MediaCodec` (encode) → `MediaMuxer` (mux) chain,
 * running IN the privileged daemon process. Replaces the scrcpy-server child for the common case.
 *
 * **Why it's faster.** The scrcpy path spawns a second `app_process`, extracts+verifies the scrcpy jar,
 * and does an abstract-socket handshake before a single sample is captured — ~1–2 s that clips the front
 * of the call, and it also adds the jar extraction to every daemon boot. Here the daemon (already a warm,
 * shell-uid process that holds `CAPTURE_AUDIO_OUTPUT`) opens `AudioRecord` directly: `startRecording()`
 * is ~milliseconds, so capture begins at the first frame with no child process and no jar.
 *
 * **Format parity.** The app creates the SAF output file from the chosen [ScrcpyAudioCodec] (Opus→.ogg,
 * AAC→.m4a), so this encodes to that exact codec/container — no app-side change. [supports] gates use to
 * a mic-type source AND a device that actually has the needed encoder; anything else falls back to scrcpy.
 */
internal class DirectAudioRecorderSession(
    private val source: ScrcpyAudioSource,
    private val codec: ScrcpyAudioCodec,
    private val bitRate: Int,
    /** The daemon's received fd copy. The muxer writes through it; [stop] closes it after finalising. */
    private val outFd: ParcelFileDescriptor,
    /**
     * The user asked to keep each side on its own channel (#74). Honoured only when the capture comes
     * back stereo and the encoder accepts it — see [StereoBitRate.encodeChannels]; otherwise mono.
     */
    private val keepStereo: Boolean = false,
    /** This capture's number in the recorder, carried by its finish line so the app never reads another capture's (BabApps #432). */
    private val finishId: Long = 0L,
    /** The AAC sample journal (G02-E §2b); None for Opus, an old app or no journal file. */
    private val journal: com.baba.callvault.media.journal.JournalSink = com.baba.callvault.media.journal.JournalSink.None,
    /**
     * G02-D3 (BabApps #393): builds the composite of a STEREO VOICE_CALL carrier capture (the recorder's own, with the sink host and the live runs it is given); null in a
     * build with the feature off or for any other source, which leaves this capture byte for byte as it was.
     */
    private val compositeFactory: ((rate: Int, liveRun: LiveCaptureZeroRun.Session) -> CallComposite)? = null,
    private val compositeHolder: CompositeHolder? = null,
) : RecordingSession {

    /** Set at start when this capture is composed; the one live-run session of this capture (see [encodeLoop]). */
    @Volatile private var composite: CallComposite? = null
    @Volatile private var compositeDriver: CompositeDriver? = null
    @Volatile private var liveRunSession: LiveCaptureZeroRun.Session? = null

    /**
     * How the encoder thread ended (BabApps #432, §2c); null while it is still finishing the file. Written once by the encoder
     * thread after it stopped the muxer and closed the descriptor, read by any binder thread.
     */
    @Volatile private var finishEnd: EncoderPump.End? = null

    /** The debug fault hooks, read once for this capture (always none in a release build). */
    private val faults = DebugFaults.current()

    /** The recorder's own word on this file: UNFINALISED until the encoder thread has stopped the muxer. */
    override fun finishLine(): String {
        val end = finishEnd ?: return FinishLine.line(finishId, FinishLine.State.UNFINALISED, null, null)
        return FinishLine.line(finishId, end.state, end.muxStopOk, end.eosReached)
    }

    private val stopRequested = AtomicBoolean(false)

    /**
     * Set by [markEnding], right after the recorder's stop claimed this capture and before the posted [stop] runs: from then on the reader
     * opens nothing and installs nothing (BabApps #569), so no fresh record can appear after the stop began.
     */
    private val ending = AtomicBoolean(false)

    /** Released by [stop] and [markEnding]: the reader's parks end on it. */
    private val stopLatch = CountDownLatch(1)

    override fun markEnding() {
        ending.set(true)
        stopLatch.countDown()
    }

    /** The record this capture holds (one at a time), with its audit id; whoever takes it out of the slot releases it, exactly once. */
    private val slot = RecordSlot<Held> { disposeHeld(it) }

    private fun disposeHeld(held: Held): Throwable? {
        val releaseError = held.port.stopAndRelease()
        // Tell the ledger the mic is closed, or every carrier call leaves a false "STILL OPEN" in the log.
        CaptureAudit.released(held.auditId, releaseError)
        return releaseError
    }

    private val readerTime = object : ReaderTime {
        override fun nowMs(): Long = System.nanoTime() / 1_000_000L
        override fun park(ms: Long): Boolean = runCatching { stopLatch.await(ms, TimeUnit.MILLISECONDS) }.getOrDefault(true)
    }

    /** The audio service's mode, for the reopen gate; built on first use (a capture that never dies never asks). */
    private val modeSource by lazy { SystemAudioReader() }

    /** The mode watch: its own thread reads the mode (and the managed-call witness when a rule needs it); the reader only asks it (BabApps #569 r4). */
    private val modeWatchLazy = lazy {
        DirectModeWatch(
            readMode = DirectFaultHooks.modeRead({ modeSource.modeRead() }, faults, readerTime::nowMs),
            readWitness = { needForeign -> witnessSource.read(needForeign) },
            clock = readerTime::nowMs,
            hasComposite = compositeDriver != null,
            log = CaptureRecoveryLog.current,
        )
    }
    private val modeWatch: DirectModeWatch by modeWatchLazy
    private val witnessSource by lazy { com.baba.callvault.server.callwatch.ManagedCallWitness.forHost() }
    @Volatile private var encoder: MediaCodec? = null
    @Volatile private var muxer: MediaMuxer? = null
    @Volatile private var readThread: Thread? = null
    @Volatile private var encodeThread: Thread? = null

    /** Set once the reader has left its loop and closed the queue, so the encoder knows to finish. */
    private val readerFinished = AtomicBoolean(false)

    /** PCM in flight between the two threads. Created in [startInternal], once the ring size is known. */
    @Volatile private var chunks: CaptureChunkQueue? = null

    /**
     * Speaker turns, published by the capture loop as it ends and read after [stop] joins it.
     *
     * Stays empty when the capture was mono, or if the loop never reached its end — degrading to "no
     * speaker data" rather than to a broken recording is the rule for everything in this file.
     */
    @Volatile private var speakerTurnsEncoded: String = ""

    override fun speakerTurns(): String = speakerTurnsEncoded

    /**
     * What the reader saw, published as it finishes so [stop] finds it — the same arrangement the
     * speaker turns use, and for the same reason: after [stop] there is nothing left to ask.
     */
    @Volatile private var captureDiagnosticsLine: String = ""

    /** What the capture measured, published as the encode loop ends (review N28); read after [stop] joined it. */
    @Volatile private var captureLevelsLine: String = ""

    /**
     * What went wrong inside the capture (review C38): reads that failed, or a thread that died. Empty on a clean call.
     * Kept apart from [captureDiagnosticsLine], which only exists once the reader has left its loop normally.
     */
    @Volatile private var readFaultLine: String = ""
    private val threadFailureLine = AtomicReference("")

    /** Says a fault where the app will read it: the capture health, and the always-on summary an app call carries. */
    private fun reportFault(line: String) {
        AppLogger.w(TAG, line)
        runCatching { CaptureRecoveryLog.current.note("capture fault", line) }
    }

    /** What the reader lost and recovered, and what the writer did about it (BabApps #569, #571); published as each finishes. */
    @Volatile private var readGaps: ReadGapStats? = null
    @Volatile private var encodeGaps: GapStats? = null

    /** The `direct gaps:` line, or "" when nothing was lost (read live: the reader and the writer each publish their part as they end). */
    private fun directGapsLine(): String = DirectGapsLine.build(readGaps, encodeGaps, chunks?.gapFrames(CaptureChunkQueue.GapKind.DROP) ?: 0L).orEmpty()

    override fun captureDiagnostics(): String =
        listOf(captureDiagnosticsLine, readFaultLine, directGapsLine(), threadFailureLine.get(), captureLevelsLine, finishLine())
            .filter { it.isNotEmpty() }.joinToString("\n")

    override fun start() {
        try {
            startInternal()
        } catch (t: Throwable) {
            // Release our OWN resources but do NOT close outFd — the caller may retry over scrcpy with it.
            // MediaMuxer(FileDescriptor) does not own the fd, so release() leaves it open for the fallback.
            cleanupPartial()
            throw t
        }
    }

    private fun startInternal() {
        // G13-D1 (PIN-2): debug-only; forces the scrcpy fallback before any AudioRecord exists. Fixed message, nothing about the call.
        if (faults.has(DebugFaults.Fault.DIRECT_START_THROW)) throw IllegalStateException("debug fault: direct start refused")
        val androidSource = source.androidAudioSource
            ?: throw UnsupportedOperationException("source ${source.cliKey} is not a mic-type source")
        val mime = encoderMimeFor(codec)

        // Capture stereo when the route allows it — that reliably gets BOTH directions (uplink on one
        // channel, the remote party's downlink on the other); mono routes fall back to 1 channel.
        val opener = DirectCaptureOpener(androidSource, SAMPLE_RATE, "direct ${source.cliKey}")
        val opened = opener.open(StereoBitRate.STEREO)
            ?: throw IllegalStateException("AudioRecord would not initialise for source $androidSource (stereo or mono)")
        val captureChannels = opened.channels
        // The debug hook `direct_read_dead` wraps the FIRST record only; in a release build `faults` is none and the record is used as it is.
        val firstPort = DirectFaultHooks.port(opened.port, faults)
        slot.install(Held(firstPort, CaptureAudit.opened("direct capture (source=$androidSource, ch=$captureChannels)"), captureChannels)) { true }
        if (compositeFactory != null && captureChannels == 2 && source == ScrcpyAudioSource.VOICE_CALL) {
            // One live-run session for this capture, made here so the composite's runs and the meter's share it (a later capture makes it stale, N2-066).
            val live = LiveCaptureZeroRun.begin()
            liveRunSession = live
            val c = compositeFactory.invoke(SAMPLE_RATE, live)
            composite = c
            compositeDriver = CompositeDriver(c, SAMPLE_RATE)
            compositeHolder?.set(c)
        }

        // ...but ENCODE MONO unless the user asked for stereo (#74). Encoding the captured stereo at the
        // user's mono bit rate splits it across the two channels — at the default 24 kbps that leaves
        // ~12 kbps per side and audibly degrades the FAR party (v1.4.4). So mono stays the default, and
        // stereo, when asked for, is encoded at StereoBitRate's floor so neither side is starved.
        var encodeChannels = StereoBitRate.encodeChannels(keepStereo, captureChannels) {
            EncoderLimits.supportsFormat(mime, SAMPLE_RATE, StereoBitRate.STEREO)
        }
        if (keepStereo && encodeChannels == StereoBitRate.MONO) {
            AppLogger.w(TAG, "Stereo output asked for but not possible here (captureCh=$captureChannels); recording mono")
        }
        // Ask the encoder what it will accept before handing it a bit rate. An out-of-range value is
        // not reliably rejected — MediaCodec can clamp it, or emit frames that decode to nothing,
        // which is a full-length recording that plays silent. Also logs the encoder and its limits,
        // so a future bug report can answer in one line what issue #18 never could.
        val enc = runCatching { openEncoder(mime, encodeChannels) }.getOrElse { refused ->
            // A stereo configure the device declines must not cost the call: record it mono instead.
            if (encodeChannels == StereoBitRate.MONO) throw refused
            AppLogger.w(TAG, "Stereo encode refused (${refused.message}); recording mono instead")
            encodeChannels = StereoBitRate.MONO
            openEncoder(mime, encodeChannels)
        }
        encoder = enc

        // Create the muxer LAST — the risky AudioRecord/encoder setup above has succeeded, so if we get
        // here the output fd is only now consumed (keeps a clean fd for the scrcpy fallback if we'd thrown).
        val mux = MediaMuxer(outFd.fileDescriptor, codec.outputFormat)
        muxer = mux

        enc.start()
        opener.start(opened.port)
        if (!opened.port.isRecording) {
            throw IllegalStateException("AudioRecord failed to enter RECORDING state")
        }
        AppLogger.i(TAG, "Direct capture started: source=${source.cliKey} codec=${codec.cliKey} captureCh=$captureChannels encodeCh=$encodeChannels rate=$SAMPLE_RATE")

        // Two threads, not one — see [CaptureChunkQueue]. The reader's only job is to keep the ring
        // empty; everything that can stall (encode, mux, file write) happens behind the queue.
        val queue = DirectCaptureConfig.newQueue(captureChannels)
        chunks = queue

        val finalEncodeChannels = encodeChannels
        modeWatch.start() // before the threads: the first ask must find a thread already reading
        val pump = EncoderPump(MediaEncoderIo(enc, mux, journal))
        encodeThread = Thread {
            runCatching {
                val result = DirectEncodeLoop(queue, pump, captureChannels, finalEncodeChannels, liveRunSession ?: LiveCaptureZeroRun.begin(), { readerFinished.get() }, faults, stopping = { stopRequested.get() || ending.get() }).run()
                captureLevelsLine = result.levelsLine
                speakerTurnsEncoded = result.speakerTurns
                encodeGaps = result.gaps
            }
                .onFailure {
                    AppLogger.w(TAG, "Direct encode loop ended: ${it.message}")
                    val line = CaptureFaultLines.threadFailed("direct encode", it.message)
                    threadFailureLine.set(line)
                    reportFault(line)
                }
            // The file is finished HERE, on the encoder's own thread, whatever the loop did (BabApps #432, #256, N2-048): EOS
            // (bounded), codec stop, muxer stop (the trailer), release, then the descriptor. stop() never touches any of them,
            // so a stop that gives up waiting no longer leaves the file without its trailer; the finish line says when it is done.
            finishOnEncoderThread(pump)
        }
            .apply { isDaemon = true; name = "direct-capture-encode" }
            .also { it.start() }

        val readLoop = DirectReadLoop(
            slot, queue, compositeDriver, readLoopHost(queue), DirectFaultHooks.opener(opener, faults), modeWatch, readerTime,
            stopped = { stopRequested.get() || ending.get() }, recoveryLog = CaptureRecoveryLog.current, dispose = ::disposeHeld,
            setPriority = { runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } },
        )
        readThread = Thread { runCatching { readLoop.run() }
            .onFailure {
                AppLogger.w(TAG, "Direct capture loop ended: ${it.message}")
                // After stop was asked the call was already captured whole: a read that throws then (a wedged HAL read let go by stop) is not a fault of the call (review i7-b1 L5).
                val line = CaptureFaultLines.threadFailed("direct capture read", it.message)
                if (!stopRequested.get() && threadFailureLine.compareAndSet("", line)) reportFault(line)
            } }
            .apply { isDaemon = true; name = "direct-capture-read" }
            .also { it.start() }
    }

    /**
     * Creates the encoder and configures it, retrying once at the codec's own recommended bit rate.
     *
     * **Why the retry (issue #28c).** "Changing from Opus to AAC failed to record the next call." A
     * `configure()` that a device refuses used to end the attempt: the direct path threw, the scrcpy
     * fallback ran with the same rejected settings, and the call recorded nothing at all. AAC-LC at
     * 48 kHz mono is refused by some hardware encoders at the low rates that suit Opus, and no clamp can
     * prevent it — the encoder advertises a range that includes the rate and then declines it anyway.
     *
     * Retrying at the codec's own recommended rate turns "nothing was recorded" into "recorded, at a
     * rate you did not pick", which is the better failure by a wide margin, and it says so in the log.
     *
     * The codec is created BY NAME, so the encoder that runs is the one whose limits were read — see
     * [EncoderLimits.encoderNameFor].
     */
    private fun openEncoder(mime: String, channels: Int): MediaCodec =
        EncoderOpener.open(mime, SAMPLE_RATE, channels, codec, bitRate, MAX_INPUT_SIZE) { AppLogger.w(TAG, it) }

    /** What the reader tells this session as it ends (the loop holds no session state). */
    private fun readLoopHost(queue: CaptureChunkQueue) = object : ReadLoopHost {
        override fun readFaults(line: String) {
            readFaultLine = line
            reportFault("direct capture read faults: $line")
        }

        override fun finishComposite() = finishComposite(queue)
        override fun readerFinished() {
            this@DirectAudioRecorderSession.readerFinished.set(true)
            queue.refusedLine()?.let { reportFault(it) }
        }
        override fun diagnostics(line: String) { captureDiagnosticsLine = line }
        override fun gaps(stats: ReadGapStats) { readGaps = stats }
    }

    private fun finishComposite(queue: CaptureChunkQueue) {
        val c = composite ?: return
        runCatching { c.sinkHostFinalPoll() }
        runCatching { compositeDriver?.finish()?.let { DirectReadLoop.offerComposed(queue, it) } }
        if (compositeHolder != null) compositeHolder.clear(c) else c.closeCandidate()
        composite = null
    }

    /**
     * Ends the file on the encoder's own thread: EOS and the drain to it (both bounded by [EncoderPump]), codec and muxer
     * stopped and released, then [outFd] closed. Publishes [finishEnd] only after all of that, so the finish line never says
     * FINALISED before the trailer was written. Never throws.
     */
    private fun finishOnEncoderThread(pump: EncoderPump) {
        if (faults.has(DebugFaults.Fault.ENC_SLOW_EOS)) runCatching { Thread.sleep(faults.ms(DebugFaults.Fault.ENC_SLOW_EOS)) }
        val end = runCatching { pump.finish() }.getOrElse { EncoderPump.End(eosReached = false, muxStopOk = false, wedged = pump.isWedged) }
        runCatching { outFd.close() }
        if (!end.confirmed) reportFault("direct capture finish: eos=${end.eosReached} mux=${if (end.muxStopOk) "ok" else "threw"} wedged=${end.wedged}")
        finishEnd = end
        AppLogger.i(TAG, "Direct capture file finished: ${finishLine()}")
    }

    override fun stop() {
        AppLogger.i(TAG, "Stopping direct capture session")
        stopRequested.set(true)
        stopLatch.countDown()
        runCatching { modeWatch.close() }
        val reader = readThread
        ReaderStop.settle(chunks, readerFinished, threadFailureLine, joinAlive = { limit ->
            try {
                reader?.join(limit)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                AppLogger.w(TAG, "Interrupted waiting for capture reader")
            }
            reader?.isAlive == true
        }, release = {
            slot.take()?.let {
                disposeHeld(it)
                CaptureAudit.assertNoneLive("after stopping direct capture")
            }
        }, report = ::reportFault)

        // The encoder now finishes the backlog, writes EOS and finalises the file on its own thread, closing the descriptor
        // last. This join only decides how long the stop waits for it: an encoder still at it after the join keeps going
        // (bounded by EncoderPump) and its finish line flips from UNFINALISED when it is done. Nothing here touches the
        // encoder, the muxer or the descriptor, so nothing is released under a live writer.
        runCatching { encodeThread?.join(StopBudget.ENCODE_JOIN_MS) }
        if (encodeThread?.isAlive == true) {
            AppLogger.e(TAG, "Encode thread still finishing after ${StopBudget.ENCODE_JOIN_MS} ms; it finishes the file on its own, and the finish line says when")
            return
        }
        AppLogger.i(TAG, "Direct capture session stopped: ${finishLine()}")
    }

    /** Releases capture resources on a failed [start] WITHOUT closing [outFd] (the caller retries scrcpy). */
    private fun cleanupPartial() {
        // A start that failed after the watch's thread started must not leave it reading for the rest of the process (design D13).
        if (modeWatchLazy.isInitialized()) runCatching { modeWatch.close() }
        slot.take()?.let { disposeHeld(it) }
        runCatching { encoder?.release() }
        runCatching { muxer?.release() }
        CaptureAudit.assertNoneLive("after stopping direct capture") // MediaMuxer.release() does NOT close the fd — outFd stays usable
        encoder = null; muxer = null
        composite?.let { compositeHolder?.clear(it) }
        composite = null; compositeDriver = null
    }

    companion object {
        private const val TAG = "CV:DirectCapture"

        private const val SAMPLE_RATE = DirectCaptureConfig.SAMPLE_RATE
        private const val READ_CHUNK_BYTES = DirectCaptureConfig.READ_CHUNK_BYTES
        private const val MAX_INPUT_SIZE = 16_384

        // The stop joins live in StopBudget (READ_JOIN_MS, ENCODE_JOIN_MS), with the EOS drain bound they must exceed.

        /**
         * True if the direct pipeline can handle this [source]+[codec] on THIS device: the source must be
         * a mic-type `AudioSource` (not output/playback capture) AND the device must have an encoder for
         * the codec's MIME. Otherwise [RecorderServer] uses the scrcpy fallback.
         */
        fun supports(source: ScrcpyAudioSource, codec: ScrcpyAudioCodec): Boolean {
            if (source.androidAudioSource == null) return false
            val mime = encoderMimeFor(codec)
            return runCatching {
                // An encoder EXISTING is not the same as it accepting our format. Recording 48 kHz
                // mono into an encoder that advertises neither is how a full-length silent file is
                // produced; better to fall back to scrcpy, which brings its own pipeline.
                // Gated on MONO: every recording can at least be mono, and stereo is an upgrade the
                // session decides on later, falling back to mono rather than to scrcpy.
                hasEncoder(mime) && EncoderLimits.supportsFormat(mime, SAMPLE_RATE, StereoBitRate.MONO)
            }.getOrDefault(false)
        }

        private fun encoderMimeFor(codec: ScrcpyAudioCodec): String = when (codec) {
            ScrcpyAudioCodec.OPUS -> MediaFormat.MIMETYPE_AUDIO_OPUS
            ScrcpyAudioCodec.AAC -> MediaFormat.MIMETYPE_AUDIO_AAC
        }

        private fun hasEncoder(mime: String): Boolean =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
    }
}

/** The reader normally closes its own queue. Give it a bounded chance to publish its last audio after release. */
internal object ReaderStop {
    fun settle(
        queue: CaptureChunkQueue?,
        finished: AtomicBoolean,
        failure: AtomicReference<String>,
        joinAlive: (Long) -> Boolean,
        release: () -> Unit,
        report: (String) -> Unit,
    ) {
        val blocked = joinAlive(StopBudget.READ_JOIN_MS)
        release()
        if (blocked && joinAlive(StopBudget.READ_SETTLE_JOIN_MS)) {
            val waited = StopBudget.READ_JOIN_MS + StopBudget.READ_SETTLE_JOIN_MS
            val line = CaptureFaultLines.threadFailed("direct capture read", "still reading at stop after $waited ms")
            if (failure.compareAndSet("", line)) report(line)
        }
        finished.set(true)
        queue?.close()
    }
}
