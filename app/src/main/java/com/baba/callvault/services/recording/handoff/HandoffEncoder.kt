/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import com.baba.callvault.data.transcripts.CapturedSpeakerTurns
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.server.EncoderLimits
import com.baba.callvault.server.StereoBitRate
import com.baba.callvault.data.health.CapturedCaptureLevels
import com.baba.callvault.server.CaptureLevelMeter
import com.baba.callvault.server.speakers.SpeakerTurnCodec
import com.baba.callvault.server.speakers.SpeakerTurnDetector
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.PcmDownmix
import java.io.FileDescriptor
import java.io.InputStream

import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.server.encoder.EncoderOpener
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.MediaEncoderIo

/**
 * APP-side encoder for a handed-off capture: reads raw interleaved PCM-16 from [pcmIn] (the cblk drain,
 * streamed over a pipe by `nativeDrainToPipe`) and encodes it to [outFd] via `MediaCodec` → `MediaMuxer`.
 *
 * This is the SAME synchronous drive as [com.baba.callvault.server.DirectAudioRecorderSession], but it
 * runs in the always-alive APP process and takes its input from a stream instead of an `AudioRecord` —
 * which is what lets the encode survive the privileged daemon dying mid-call.
 *
 * BabApps #432: [prepare] opens the codec and the muxer on the caller's thread BEFORE the capture is called live, so a
 * refused encoder falls back to the recorder's own capture instead of costing the call (N2-006, #266); the feed and the
 * finish go through [EncoderPump], so every wait is bounded (#205); and [encodeBlocking] returns a [Result] that says
 * whether the file was really finished, with the levels it measured, for the late finish (#388 hole 3).
 */
class HandoffEncoder(
    private val pcmIn: InputStream,
    private val outFd: FileDescriptor,
    private val sampleRate: Int = 16_000,
    /** Channels in the incoming PCM stream (1 mono, 2 interleaved stereo). */
    private val captureChannels: Int = 1,
    /**
     * true → downmix stereo to mono (the default file). false → keep L/R apart (#74 stereo output),
     * when the encoder accepts two channels; otherwise it still records mono.
     */
    private val downmixToMono: Boolean = true,
    private val mime: String = MediaFormat.MIMETYPE_AUDIO_AAC,
    private val muxerFormat: Int = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
    private val bitRate: Int = 64_000,
    /** The AAC sample journal (G02-E §2b): records only samples the muxer accepted, after the write; closed with the muxer. */
    private val journal: com.baba.callvault.media.journal.JournalSink = com.baba.callvault.media.journal.JournalSink.None,
    /** The capture session this encoder's turns and levels are published under (N2-050). */
    private val captureSessionId: Long = com.baba.callvault.server.CaptureSessionIds.NONE,
    /** Whether the windows being read may count toward the capture's shape: mute and hold read clear (G02-D2, design §3.5a). Read once per read. */
    private val shapeCounting: () -> Boolean = { true },
) {
    /** A span of the file that was not captured: where it starts in the file's timeline and how long it is (G02-D2, a takeover's gap). */
    data class GapSpanMs(val startMs: Long, val lengthMs: Long)

    /**
     * What one encode produced. [confirmed] only when the tail reached EOS and the muxer wrote its trailer. [gaps] are the spans a takeover
     * marked (in the encoded timeline) and [shape] how this capture's channels related (UNKNOWN when too short or too quiet to tell).
     */
    data class Result(
        val levels: CaptureLevels?, val end: EncoderPump.End?, val encodedSeconds: Float,
        val gaps: List<GapSpanMs> = emptyList(), val shape: CaptureShape = CaptureShape.UNKNOWN,
    ) {
        val confirmed: Boolean get() = end?.confirmed == true
    }

    /** Seconds of audio actually written, readable after [encodeBlocking] returns. */
    @Volatile
    var encodedSeconds: Float = 0f
        private set

    /**
     * False once a stop gave up waiting for this encoder: it is a late one, and the call it belonged to is over. Its speaker turns
     * and capture levels are then not published, because the global holders they go to may by then belong to a newer call.
     * The late finish takes them from [Result] instead.
     */
    @Volatile
    var publishOutputs: Boolean = true

    private val faults = DebugFaults.current()

    private val gapPlan = GapPlan()
    internal val retrySegments = RetrySegments(sampleRate, captureChannels)

    /** The first gap's length, asked BEFORE its zeros are written to the pipe: they are the first frames of the next read (design §3.2 step 6, L3). */
    fun markGapNext(frames: Long) = gapPlan.markNext(frames)

    /** A mid-stream gap that begins after [streamOutFrame] frames of the takeover stream's output; made exact against the encoder's own frame count. */
    fun markGapAtStream(streamOutFrame: Long, frames: Long) = gapPlan.markAtStream(streamOutFrame, frames)

    /** The takeover's both-sides check never passed: what follows the first gap was not checked (said at the end of the call). */
    fun noteTakeoverUnchecked() { runCatching { com.baba.callvault.data.health.CapturedGaps.markUnchecked(captureSessionId) } }

    @Volatile private var shapeSnapshot: CaptureShape = CaptureShape.UNKNOWN

    /** This capture's shape as of about half a second ago: an in-process volatile read, taken by the drain thread when a takeover begins. */
    fun shapeNow(): CaptureShape = shapeSnapshot

    companion object {
        /** Test hook: whether the last encoder was abandoned. */
        @Volatile internal var lastAbandonedForTest: Boolean = false
        private const val TAG = "CV:HandoffEnc"
        private const val READ_CHUNK_BYTES = 4096
        private const val MAX_INPUT_SIZE = 16_384

        /** The shape is re-read about twice a second (21 ms of stereo per read), so the drain thread's in-process read stays cheap and fresh. */
        private const val SHAPE_SNAPSHOT_EVERY_READS = 24
    }

    private var enc: MediaCodec? = null
    private var mux: MediaMuxer? = null
    private var encodeChannels = StereoBitRate.MONO

    /**
     * Opens and starts the codec and creates the muxer, on the CALLING thread, before the capture is live (N2-006). Throws
     * when it cannot; then nothing it opened is left open (the caller closes [pcmIn] and the pipe's write end, and records
     * through the recorder instead). The muxer does not own [outFd], so the fallback can still write into it.
     */
    /**
     * Set when the receiver gave up waiting for [prepare] (round 2, M2): the late open must never become a second writer on
     * [outFd], which the fallback capture now writes. Checked before the muxer is created and before the codec starts.
     */
    @Volatile private var abandoned = false

    /** The receiver's bound passed: whatever [prepare] opens from now on is released by [prepare] itself. */
    fun abandon() {
        abandoned = true
        lastAbandonedForTest = true
    }

    fun prepare() {
        if (faults.has(DebugFaults.Fault.ENC_OPEN_THROW)) throw IllegalStateException("debug fault enc_open_throw")
        // A codec service that hangs the open (debug only), to prove the bound.
        if (faults.has(DebugFaults.Fault.ENC_OPEN_STALL)) runCatching { Thread.sleep(faults.ms(DebugFaults.Fault.ENC_OPEN_STALL)) }
        var channels = StereoBitRate.encodeChannels(!downmixToMono, captureChannels) {
            EncoderLimits.supportsFormat(mime, sampleRate, StereoBitRate.STEREO)
        }
        if (!downmixToMono && channels == StereoBitRate.MONO) {
            AppLogger.w(TAG, "Stereo output asked for but not possible here (captureCh=$captureChannels); recording mono")
        }
        val codec = runCatching { openEncoder(channels) }.getOrElse { refused ->
            // A stereo configure the device declines must not cost the call: record it mono instead.
            if (channels == StereoBitRate.MONO) throw refused
            AppLogger.w(TAG, "Stereo encode refused (${refused.message}); recording mono instead")
            channels = StereoBitRate.MONO
            openEncoder(channels)
        }
        var muxer: MediaMuxer? = null
        var ready = false
        try {
            if (abandoned) throw IllegalStateException("the open was given up on; not creating a muxer on a descriptor the fallback owns")
            muxer = MediaMuxer(outFd, muxerFormat)
            if (abandoned) throw IllegalStateException("the open was given up on; not starting the codec")
            codec.start()
            // Given up on while it opened (round 3, L2): released here, never left as a live codec and muxer on the output.
            if (abandoned) throw IllegalStateException("the open was given up on after it started")
            ready = true
        } finally {
            // Nothing opened here is left open on a throw; the muxer does not own outFd, so the fallback can still use it.
            if (!ready) {
                runCatching { codec.release() }
                runCatching { muxer?.release() }
            }
        }
        enc = codec
        mux = muxer
        encodeChannels = channels
        AppLogger.i(TAG, "HandoffEncoder prepared: mime=$mime rate=$sampleRate captureCh=$captureChannels encodeCh=$channels bitRate=$bitRate")
    }

    /**
     * Runs the read → encode → mux loop on the CALLING thread until [pcmIn] reaches EOF (native closed the pipe write end at
     * drain-end / stop), then finishes the file through [EncoderPump.finish] (bounded) on this same thread. [pcmIn] is closed
     * on every exit, a throw included, so the native drain never writes into a pipe nobody will read. Blocking.
     */
    fun encodeBlocking(): Result {
        try {
            if (enc == null) prepare()
            val codec = enc ?: throw IllegalStateException("encoder not prepared")
            val muxer = mux ?: throw IllegalStateException("muxer not prepared")
            return encodeWith(MediaEncoderIo(codec, muxer, journal))
        } finally {
            runCatching { pcmIn.close() }
        }
    }

    private fun encodeWith(io: MediaEncoderIo): Result {
        val stereoCapture = captureChannels == StereoBitRate.STEREO
        val downmix = stereoCapture && encodeChannels == StereoBitRate.MONO
        val outFrameBytes = encodeChannels * 2 // PCM-16 output frame size
        val pump = EncoderPump(io)
        var totalFrames = 0L
        val pcm = ByteArray(READ_CHUNK_BYTES)
        val mono = ByteArray(READ_CHUNK_BYTES / 2) // downmix target (stereo → half the bytes)
        // Who was speaking when, taken from the same frames and at the same moment as the direct
        // path takes it: after the capture, before any downmix destroys the separation. Keyed on the
        // CAPTURE — keying it on the downmix is what cost the 2026-09-15 stereo probe its labels on
        // carrier calls. Only a stereo capture carries it — a mono one has nothing to compare.
        val speakers = if (stereoCapture) SpeakerTurnDetector(sampleRate) else null
        // Loudness per channel before the downmix (review N28), published at the end like the turns.
        // This encoder's own session: if the call ends and another begins while it is still finishing, its zeros stop counting (N2-066).
        val liveRun = com.baba.callvault.server.LiveCaptureZeroRun.begin()
        val meter = CaptureLevelMeter.forLiveRun(captureChannels, sampleRate, liveRun)
        val shapeMeter = CaptureShapeMeter(captureChannels, sampleRate)
        var inputFrames = 0L
        var reads = 0
        var levels: CaptureLevels? = null
        var end: EncoderPump.End? = null
        if (faults.has(DebugFaults.Fault.ENC_FEED_STALL)) runCatching { Thread.sleep(faults.ms(DebugFaults.Fault.ENC_FEED_STALL)) }
        try {
            while (true) {
                val read = readFull(pcm, captureChannels * 2) // whole frames only (avoids split-frame downmix)
                if (read < 0) break // native closed the pipe → end of capture
                if (read == 0) continue

                // A takeover's gap is not measured: its frames close GAP windows, and the shape meter never sees them (G02-D2).
                val segments = gapPlan.split(inputFrames, read / (captureChannels * 2))
                inputFrames += read / (captureChannels * 2)
                runCatching {
                    val counting = shapeCounting()
                    var off = 0
                    for (seg in segments) {
                        val bytes = seg.frames * captureChannels * 2
                        if (seg.gap) {
                            meter.acceptGap(seg.frames)
                        } else {
                            meter.accept(pcm, off, bytes)
                            shapeMeter.accept(pcm, off, bytes, counting)
                        }
                        off += bytes
                    }
                    if (++reads % SHAPE_SNAPSHOT_EVERY_READS == 0) shapeSnapshot = shapeMeter.shape()
                }.onFailure { AppLogger.w(TAG, "Level measurement failed; continuing without it: ${it.message}") }

                // Guarded: a recording that works is worth more than a label, so a fault in
                // detection must cost the turns and nothing else.
                if (speakers != null) {
                    runCatching { speakers.accept(pcm, read) }
                        .onFailure { AppLogger.w(TAG, "Speaker detection failed; continuing without turns: ${it.message}") }
                }

                // Downmix interleaved stereo (average L+R), or pass the captured PCM through unchanged.
                val (buf, len) = if (downmix) mono to PcmDownmix.stereoToMono(pcm, read, mono) else pcm to read

                // Feed the chunk and never drop it while the codec is merely busy: the pump drains (which frees a buffer) and
                // retries. A codec that frees nothing for EncoderPump.FEED_WEDGE_MS is wedged: the chunk and every later one
                // are dropped and counted, and the pipe keeps being read, so the native stage does not grow behind it.
                val fed = pump.feed(buf, len, totalFrames * 1_000_000L / sampleRate)
                if (fed == EncoderPump.Feed.QUEUED || fed == EncoderPump.Feed.RECOVERED) totalFrames += len / outFrameBytes
            }

            // Published before the tail is flushed, so the turns are waiting by the time the
            // recording is catalogued and the app comes looking for them.
            if (speakers != null && publishOutputs) {
                runCatching { CapturedSpeakerTurns.publish(captureSessionId, SpeakerTurnCodec.encode(speakers.finish())) }
                    .onFailure { AppLogger.w(TAG, "Could not encode speaker turns: ${it.message}") }
            }
            levels = runCatching { retrySegments.attach(meter.levels().copy(encodeChannels = encodeChannels)) }.getOrNull()
            if (publishOutputs) levels?.let { l -> runCatching { CapturedCaptureLevels.publish(captureSessionId, l) }
                .onFailure { AppLogger.w(TAG, "Could not publish the capture levels: ${it.message}") } }
            // A takeover's gaps, for the details file's callvault.gaps[] (r2 H3): published with the levels, before the call-end code looks for them.
            if (publishOutputs) gapSpans().takeIf { it.isNotEmpty() }?.let { spans ->
                runCatching { com.baba.callvault.data.health.CapturedGaps.publish(captureSessionId, spans.map { com.baba.callvault.data.health.CapturedGap(it.startMs, it.lengthMs) }) }
                    .onFailure { AppLogger.w(TAG, "Could not publish the gaps: ${it.message}") }
            }
        } finally {
            if (faults.has(DebugFaults.Fault.ENC_SLOW_EOS)) runCatching { Thread.sleep(faults.ms(DebugFaults.Fault.ENC_SLOW_EOS)) }
            // EOS, the drain to it, codec and muxer stop and release: all bounded, all on this thread (BabApps #432, #205).
            end = runCatching { pump.finish() }.getOrNull()
            enc = null
            mux = null
        }
        encodedSeconds = totalFrames / sampleRate.toFloat()
        val shape = runCatching { shapeMeter.shape() }.getOrDefault(CaptureShape.UNKNOWN)
        shapeSnapshot = shape
        val gaps = gapSpans()
        AppLogger.i(TAG, "HandoffEncoder finished: $totalFrames frames (${encodedSeconds}s) eos=${end?.eosReached} mux=${end?.muxStopOk} wedged=${end?.wedged} dropped=${pump.droppedChunks}")
        return Result(levels, end, encodedSeconds, gaps, shape)
    }

    /** The gaps handed out so far, in ms of the file's timeline. */
    private fun gapSpans(): List<GapSpanMs> = gapPlan.done.map { GapSpanMs(it.startFrame * 1000L / sampleRate, it.frames * 1000L / sampleRate) }

    /** Mono and stereo alike: [EncoderOpener]'s clamp, by-name create and retry at the codec's own rate (#266). Throws if refused. */
    private fun openEncoder(channels: Int): MediaCodec {
        val codec = ScrcpyAudioCodec.entries.firstOrNull { it.mimeType == mime }
        return EncoderOpener.open(mime, sampleRate, channels, codec, bitRate, MAX_INPUT_SIZE) { AppLogger.w(TAG, it) }
    }

    /** Reads into [buf] and returns a byte count that is a whole multiple of [align] (or -1 at EOF). */
    private fun readFull(buf: ByteArray, align: Int): Int {
        var n = pcmIn.read(buf, 0, buf.size)
        if (n < 0) return -1
        while (n % align != 0) { // top up so a frame is never split across the downmix boundary
            val r = pcmIn.read(buf, n, align - (n % align))
            if (r < 0) break
            n += r
        }
        return n
    }

}
