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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
    @Volatile private var audioRecord: AudioRecord? = null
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
    @Volatile private var threadFailureLine: String = ""

    /** Says a fault where the app will read it: the capture health, and the always-on summary an app call carries. */
    private fun reportFault(line: String) {
        AppLogger.w(TAG, line)
        runCatching { CaptureRecoveryLog.current.note("capture fault", line) }
    }

    override fun captureDiagnostics(): String =
        listOf(captureDiagnosticsLine, readFaultLine, threadFailureLine, captureLevelsLine, finishLine())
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
        val (record, captureChannels) = openAudioRecord(androidSource)
        auditId = CaptureAudit.opened("direct capture (source=$androidSource, ch=$captureChannels)")
        audioRecord = record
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
        HostAudioRecord.start("direct ${source.cliKey}", record)
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw IllegalStateException("AudioRecord failed to enter RECORDING state")
        }
        AppLogger.i(TAG, "Direct capture started: source=${source.cliKey} codec=${codec.cliKey} captureCh=$captureChannels encodeCh=$encodeChannels rate=$SAMPLE_RATE")

        // Two threads, not one — see [CaptureChunkQueue]. The reader's only job is to keep the ring
        // empty; everything that can stall (encode, mux, file write) happens behind the queue.
        val queue = CaptureChunkQueue(READ_CHUNK_BYTES, QUEUE_CAPACITY_CHUNKS)
        chunks = queue

        val finalEncodeChannels = encodeChannels
        val pump = EncoderPump(MediaEncoderIo(enc, mux, journal))
        encodeThread = Thread {
            runCatching { encodeLoop(queue, pump, captureChannels, finalEncodeChannels) }
                .onFailure {
                    AppLogger.w(TAG, "Direct encode loop ended: ${it.message}")
                    threadFailureLine = CaptureFaultLines.threadFailed("direct encode", it.message)
                    reportFault(threadFailureLine)
                }
            // The file is finished HERE, on the encoder's own thread, whatever the loop did (BabApps #432, #256, N2-048): EOS
            // (bounded), codec stop, muxer stop (the trailer), release, then the descriptor. stop() never touches any of them,
            // so a stop that gives up waiting no longer leaves the file without its trailer; the finish line says when it is done.
            finishOnEncoderThread(pump)
        }
            .apply { isDaemon = true; name = "direct-capture-encode" }
            .also { it.start() }

        readThread = Thread { runCatching { readLoop(record, queue, captureChannels) }
            .onFailure {
                AppLogger.w(TAG, "Direct capture loop ended: ${it.message}")
                // After stop was asked the call was already captured whole: a read that throws then (a wedged HAL read let go by stop) is not a fault of the call (review i7-b1 L5).
                if (threadFailureLine.isEmpty() && !stopRequested.get()) {
                    threadFailureLine = CaptureFaultLines.threadFailed("direct capture read", it.message)
                    reportFault(threadFailureLine)
                }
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

    /**
     * Empties the `AudioRecord` ring and does nothing else — issue #28b.
     *
     * **This loop must never wait.** The ring holds ~80 ms; anything it waits for is audio Android
     * discards silently. So a chunk is read, handed to [queue], and the loop comes straight back. All
     * the work that can stall — speaker detection, downmix, encode, mux, file write — happens on the
     * encoder thread behind the queue. The native handoff path has worked this way for years
     * (`audiohandoff.cpp`, *"DECOUPLE ring consumption from downstream"*); the direct path did not, and
     * a stall anywhere in its chain came out as the same chunk-aligned splice as issue #28a.
     *
     * Losses that happen anyway are counted rather than silent: [RingOverrunLedger] compares frames the
     * hardware produced against frames we read, so the reporter's next debug report can finally say
     * whether his phone overruns the ring or not.
     */
    private fun readLoop(record: AudioRecord, queue: CaptureChunkQueue, captureChannels: Int) {
        // The audio thread priority the platform reserves for exactly this: a loop that must not be late.
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }

        val pcm = ByteArray(READ_CHUNK_BYTES)
        val captureBytesPerFrame = 2 * captureChannels
        // We always trail the hardware by up to the ring's own occupancy; only a deficit LARGER than the
        // ring means frames fell out of it. The floor keeps an unusually small ring from crying wolf.
        val ringFrames = runCatching { record.bufferSizeInFrames }.getOrDefault(0)
        val ledger = RingOverrunLedger(SAMPLE_RATE, maxOf(ringFrames, MIN_TOLERANCE_FRAMES))
        val startNanos = System.nanoTime()
        // #422, measure first: each routing change is set beside each new loss. Registration failing changes nothing about the capture.
        val routeLoss = RouteLossTally()
        val routeListener = android.media.AudioRouting.OnRoutingChangedListener { routeLoss.noteRouteChange(android.os.SystemClock.elapsedRealtime()) }
        val listening = runCatching { record.addOnRoutingChangedListener(routeListener, null) }
            .onFailure { AppLogger.d(TAG, "routing listener not registered: ${it.javaClass.simpleName}") }.isSuccess
        var framesRead = 0L
        var chunksRead = 0L
        var sinceSample = 0
        // Counts failed reads and says the first; it never waits and never ends the loop, so the capture behaves as before.
        val faults = ReadFaultTally()

        try {
            while (!stopRequested.get()) {
                val read = record.read(pcm, 0, pcm.size)
                if (faults.onRead(read)) {
                    AppLogger.w(TAG, "Direct capture read failed: $read (${CaptureFaultLines.codeName(read)}); further failures are counted, not logged")
                }
                if (read <= 0) continue
                framesRead += read / captureBytesPerFrame
                val driver = compositeDriver
                if (driver == null) {
                    queue.offer(pcm, read) // counted inside; never blocks
                } else {
                    if (chunksRead++ % COMPOSITE_STAMP_EVERY == 0L) driver.refreshClock(runCatching { timestampOf(record) }.getOrNull())
                    offerComposed(queue, driver.push(pcm, read))
                }

                if (++sinceSample < LEDGER_SAMPLE_CHUNKS) continue
                sinceSample = 0
                if (ledger.sample(framesRead, System.nanoTime() - startNanos)) {
                    routeLoss.noteNewLoss(android.os.SystemClock.elapsedRealtime())
                    AppLogger.w(TAG, "Capture fell behind: ${ledger.lostMillis} ms of audio lost so far to ring overrun")
                }
            }
        } finally {
            if (listening) runCatching { record.removeOnRoutingChangedListener(routeListener) }
            faults.summary()?.let { line ->
                readFaultLine = line
                reportFault("direct capture read faults: $line")
            }
            // The composite's tail leaves before the queue closes (everything held is verified or zeroed), and its sink goes with it.
            finishComposite(queue)
            // In the finally (BabApps #432, S3 note): a read loop that threw must still tell the encoder that nothing more is coming.
            readerFinished.set(true)
            queue.close()
        }

        // Published for the app to read after stop(), because the log below only survives in a bug
        // report if the reporter had debug logging on before the call — see IRecorderService.
        captureDiagnosticsLine = listOfNotNull(
            ledger.summary()?.let { "overrunMs=${ledger.lostMillis} overruns=${ledger.overrunEvents}" },
            "routeChanges=${routeLoss.routeChanges} overrunsOnRoute=${routeLoss.onRoute} overrunsElsewhere=${routeLoss.elsewhere}".takeIf { routeLoss.routeChanges > 0 },
            "droppedChunks=${queue.droppedChunks}".takeIf { queue.droppedChunks > 0 },
            "peakBacklog=${queue.peakDepth}".takeIf { queue.peakDepth > QUEUE_DEPTH_WORTH_REPORTING },
        ).joinToString(" ")

        // Silent when the device kept up, which is the normal case on every phone we have.
        ledger.summary()?.let { AppLogger.w(TAG, it) }
        if (queue.droppedChunks > 0) {
            AppLogger.w(
                TAG,
                "Encoder backlog: ${queue.droppedChunks} chunk(s) dropped because the encode thread " +
                    "stayed more than $QUEUE_CAPACITY_CHUNKS chunks behind (peak depth ${queue.peakDepth})",
            )
        } else if (queue.peakDepth > QUEUE_DEPTH_WORTH_REPORTING) {
            AppLogger.i(TAG, "Encoder backlog peaked at ${queue.peakDepth} chunk(s) — nothing lost")
        }
    }

    /** The composite's output into the queue: PCM in chunk-sized pieces; a lost span as zeros (the timeline stays whole); a far change needs nothing here (the zeros of its gap are already in the PCM). */
    private fun offerComposed(queue: CaptureChunkQueue, parts: List<DrivenPart>) {
        for (part in parts) when (part) {
            is DrivenPart.Pcm -> {
                var off = 0
                while (off < part.bytes.size) {
                    val n = minOf(READ_CHUNK_BYTES, part.bytes.size - off)
                    queue.offer(if (off == 0 && n == part.bytes.size) part.bytes else part.bytes.copyOfRange(off, off + n), n)
                    off += n
                }
            }
            is DrivenPart.Gap -> {
                var left = part.frames * 4
                while (left > 0) { val n = minOf(left, READ_CHUNK_BYTES.toLong()).toInt(); queue.offer(ByteArray(n), n); left -= n }
            }
            is DrivenPart.Swap -> {}
        }
    }

    private fun finishComposite(queue: CaptureChunkQueue) {
        val c = composite ?: return
        runCatching { c.sinkHostFinalPoll() }
        runCatching { compositeDriver?.finish()?.let { offerComposed(queue, it) } }
        if (compositeHolder != null) compositeHolder.clear(c) else c.closeCandidate()
        composite = null
    }

    private fun timestampOf(record: AudioRecord): Pair<Long, Long>? {
        val ts = android.media.AudioTimestamp()
        return if (record.getTimestamp(ts, android.media.AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) ts.nanoTime to ts.framePosition else null
    }

    /**
     * Takes PCM from [queue], feeds it to [enc], and muxes the encoded output into [mux] until the reader
     * has finished and the queue is drained. Standard synchronous MediaCodec drive: queue input with a
     * monotonic sample-count PTS, drain output, add the track on INFO_OUTPUT_FORMAT_CHANGED (its format
     * carries the Opus/AAC CSD).
     *
     * Everything here may stall without costing audio — that is the whole point of the queue in front.
     */
    private fun encodeLoop(
        queue: CaptureChunkQueue,
        pump: EncoderPump,
        captureChannels: Int,
        encodeChannels: Int,
    ) {
        val mono = ByteArray(READ_CHUNK_BYTES / 2)   // downmix target (half the samples of stereo input)
        val stereoCapture = captureChannels == StereoBitRate.STEREO
        // Downmix only a stereo capture that is being encoded mono. Stereo output (#74) feeds it as is.
        val downmix = stereoCapture && encodeChannels == StereoBitRate.MONO
        // Speaker turns come free from the stereo buffer we already hold: the two directions are on
        // separate channels here. Keyed on the CAPTURE, not on the downmix, so stereo output keeps its
        // labels too. Only a stereo capture carries it — a mono route has nothing to compare.
        val speakers = if (stereoCapture) SpeakerTurnDetector(SAMPLE_RATE) else null
        // Loudness per channel, from the same buffer and before the same downmix (review N28): whether the call
        // was heard at all. One pass over bytes already in memory.
        // One live-run session per capture: a later capture makes this one's publishes stale (N2-066).
        val liveRun = liveRunSession ?: LiveCaptureZeroRun.begin()
        val meter = CaptureLevelMeter.forLiveRun(captureChannels, SAMPLE_RATE, liveRun)
        var totalFrames = 0L
        if (faults.has(DebugFaults.Fault.ENC_FEED_STALL)) runCatching { Thread.sleep(faults.ms(DebugFaults.Fault.ENC_FEED_STALL)) }
        // PCM-16: 2 bytes per sample per channel, matching what we feed the encoder. Getting this wrong
        // for stereo would run the timestamps at twice real time.
        val bytesPerFrame = 2 * encodeChannels

        while (true) {
            val chunk = queue.take(TAKE_TIMEOUT_MS)
            if (chunk == null) {
                if (readerFinished.get()) break // reader gone and nothing left in the queue
                continue
            }
            val pcm = chunk.bytes
            val read = chunk.length

            runCatching { meter.accept(pcm, read) }
                .onFailure { AppLogger.w(TAG, "Level measurement failed; continuing without it: ${it.message}") }

            // Read the channels BEFORE the downmix averages them away. Guarded: a recording that works
            // is worth more than a label, so a fault here must cost the turns and nothing else.
            if (speakers != null) {
                runCatching { speakers.accept(pcm, read) }
                    .onFailure { AppLogger.w(TAG, "Speaker detection failed; continuing without turns: ${it.message}") }
            }

            // Mono output: downmix a stereo capture (average L+R). A mono capture, or stereo output,
            // goes to the encoder as captured.
            val (buf, len) = if (downmix) mono to PcmDownmix.stereoToMono(pcm, read, mono) else pcm to read

            // Never drop a chunk just because the encoder was momentarily busy: the pump drains (which frees an input
            // buffer) and retries, MAX_FEED_ATTEMPTS times, then drops this one chunk and counts it (issue #28: a drop must
            // not splice the timeline, so totalFrames moves only for a queued chunk). A codec that frees nothing for
            // EncoderPump.FEED_WEDGE_MS is wedged: later chunks are dropped at once, and the finish says the tail is unconfirmed.
            val fed = pump.feed(buf, len, totalFrames * 1_000_000L / SAMPLE_RATE, maxAttempts = MAX_FEED_ATTEMPTS)
            if (fed == EncoderPump.Feed.QUEUED || fed == EncoderPump.Feed.RECOVERED) totalFrames += len / bytesPerFrame
            queue.recycle(chunk)
        }

        // Silent when nothing went wrong, which is the normal case on every device we have.
        if (pump.recoveredChunks > 0 || pump.droppedChunks > 0) {
            AppLogger.i(
                TAG,
                "Encoder feed: recovered ${pump.recoveredChunks} chunk(s) by draining and retrying, " +
                    "dropped ${pump.droppedChunks} after $MAX_FEED_ATTEMPTS attempts (wedged=${pump.isWedged})",
            )
        }

        // Published like the turns, and for the same reason; the app reads it from captureDiagnostics().
        captureLevelsLine = runCatching { CaptureLevels.wireText(meter.levels()) }.getOrDefault("")
        // Publish the turns before finalising, so stop() finds them once it has joined this thread.
        if (speakers != null) {
            runCatching { speakerTurnsEncoded = SpeakerTurnCodec.encode(speakers.finish()) }
                .onFailure { AppLogger.w(TAG, "Could not encode speaker turns: ${it.message}") }
        }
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
        // The reader leaves its loop on the flag and closes the queue, which is what tells the encoder
        // nothing more is coming.
        runCatching { readThread?.join(StopBudget.READ_JOIN_MS) }
        // Releasing the record also unblocks a read wedged in the HAL, which is the only way the reader
        // can miss the flag.
        runCatching { audioRecord?.stop() }
        // Tell the ledger the mic is closed, or every carrier call leaves a false "STILL OPEN" in the log.
        val releaseError = runCatching { audioRecord?.release() }.exceptionOrNull()
        if (auditId != 0) {
            CaptureAudit.released(auditId, releaseError)
            auditId = 0
            CaptureAudit.assertNoneLive("after stopping direct capture")
        }
        // Belt and braces for exactly that case: close the queue ourselves, so the encoder is never left
        // waiting for a chunk that is not coming.
        readerFinished.set(true)
        runCatching { chunks?.close() }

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
        CaptureAudit.released(auditId, runCatching { audioRecord?.release() }.exceptionOrNull())
        auditId = 0
        runCatching { encoder?.release() }
        runCatching { muxer?.release() }
        CaptureAudit.assertNoneLive("after stopping direct capture") // MediaMuxer.release() does NOT close the fd — outFd stays usable
        audioRecord = null; encoder = null; muxer = null
        composite?.let { compositeHolder?.clear(it) }
        composite = null; compositeDriver = null
    }

    /** Ledger id for the capture this session holds, so a leak names itself in the report. */
    @Volatile private var auditId: Int = 0

    private fun openAudioRecord(androidSource: Int): Pair<AudioRecord, Int> {
        for (channelMask in intArrayOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO)) {
            val channels = if (channelMask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            // shell uid holds CAPTURE_AUDIO_OUTPUT; the daemon is not an app. Opened through the host's one opener,
            // which survives vivo's modified constructor (otherwise every vivo phone call fell back to scrcpy).
            val rec = HostAudioRecord.open(
                "direct capture (source=$androidSource, ch=$channels)", androidSource, SAMPLE_RATE, channelMask,
                AudioFormat.ENCODING_PCM_16BIT, minBuf * BUFFER_FACTOR,
            )
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) return rec to channels
            runCatching { rec?.release() }
        }
        throw IllegalStateException("AudioRecord would not initialise for source $androidSource (stereo or mono)")
    }

    companion object {
        private const val TAG = "CV:DirectCapture"

        /** Match scrcpy's output so the muxed file is equivalent (48 kHz). */
        private const val SAMPLE_RATE = 48_000

        private const val READ_CHUNK_BYTES = 4096
        private const val COMPOSITE_STAMP_EVERY = 25L

        private const val MAX_INPUT_SIZE = 16_384
        private const val BUFFER_FACTOR = 4

        /**
         * How many drain-and-retry attempts a chunk gets before it is given up on.
         *
         * Bounded on purpose. The equivalent loop in HandoffEncoder is unbounded, which is fine
         * until an encoder wedges — then it spins the capture thread forever while the AudioRecord
         * ring overruns behind it, and a crackle becomes a dead recording. Three attempts, each
         * after a drain that frees a buffer, comfortably covers a codec that is merely busy;
         * anything past that is a codec that is not coming back, and losing one chunk loudly beats
         * losing the call quietly.
         *
         * Verified by measurement, not by reasoning: with a fault injected every 20th chunk on an
         * OP12, 82 of 82 forced failures recovered and none were dropped, and the splice signature
         * present in the un-fixed recording (p = 4.9e-3 at the predicted spacing) was gone
         * (p = 0.92). See docs/dev-notes/2026-09-05-github-issues-25-28-triage.md.
         */
        private const val MAX_FEED_ATTEMPTS = 3

        // The stop joins live in StopBudget (READ_JOIN_MS, ENCODE_JOIN_MS), with the EOS drain bound they must exceed.

        /**
         * Chunks the reader may run ahead of the encoder — ~5 seconds at 21.3 ms a chunk, under 1 MB.
         *
         * It only has to cover a transient: a stall this long is not an encoder hiccup, it is an encoder
         * that has stopped. Beyond it chunks are dropped and counted, which is the same loss the ring
         * overrun used to cause but visible in the log instead of silent.
         */
        private const val QUEUE_CAPACITY_CHUNKS = 240

        /** ~1 s of backlog: healthy runs sit at 0–1, so anything near this is worth saying out loud. */
        private const val QUEUE_DEPTH_WORTH_REPORTING = 48

        /** How long the encoder waits for a chunk before re-checking whether the reader has finished. */
        private const val TAKE_TIMEOUT_MS = 100L

        /** Overrun accounting runs every ~0.5 s; `getTimestamp` is cheap but not free. */
        private const val LEDGER_SAMPLE_CHUNKS = 24

        /**
         * The smallest deficit that counts as loss (100 ms), whatever the ring size says.
         *
         * The ring is the honest tolerance — we legitimately trail the hardware by up to its occupancy —
         * but a device reporting an unusually small one would otherwise turn ordinary scheduling jitter
         * into a stream of overrun warnings.
         */
        private const val MIN_TOLERANCE_FRAMES = 4_800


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
