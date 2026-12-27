/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.baba.callvault.server.CaptureLevelMeter
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.integrations.adb.BoundedName

/**
 * The post-call level record of a scrcpy-fallback file (BabApps #432, §2e). scrcpy carries encoded packets, so nothing is measured
 * live; the finished file is decoded once, after the call, off the main thread, into the same [CaptureLevelMeter] the live paths
 * use. It is the only way that path can be caught silent.
 *
 * Brief correction 6: the record is LOSSY ([CaptureLevels.lossy]). A codec may turn digital silence into faint noise and adds
 * priming, so the verdict reads only "heard" or "no sound" from it, never the exact-zero rules. A decode that hits its bound
 * ([BOUND_MS], 📐 a 1-hour Opus call is about 36 s on the OP9 class) or whose decoder fails part-way gives a CUT record (the part
 * measured; the rest not measured, never silence); one that cannot open the file, or decodes nothing, gives no record at all.
 */
object ScrcpyLevelDecode {

    /** Decoded PCM-16 interleaved, chunk by chunk; null at the end. May throw (a decoder that died or gave nothing for too long). */
    interface PcmSource : java.io.Closeable {
        val channels: Int
        val sampleRate: Int
        fun next(): ByteArray?
    }

    /** [levels] null = not measured. [note] is for the always-on line (no names, no message text). */
    data class Outcome(
        val levels: CaptureLevels?,
        val cut: Boolean,
        val note: String,
        /** [note] as a typed line, which is what the always-on line carries. */
        val noteLine: SafeLine = SafeLine.of(CallLines.LV_WHOLE_FILE),
    )

    /** The whole decode, the file open included, at most (round 5, M4); the engine's watchdog. */
    const val WATCHDOG_MS = 90_000L

    /** The decode loop's own bound, inside the watchdog so the record (cut) comes back before it. */
    const val BOUND_MS = WATCHDOG_MS - 10_000L

    fun measure(open: () -> PcmSource, boundMs: Long = BOUND_MS, now: () -> Long = { System.nanoTime() / 1_000_000L }): Outcome {
        val deadline = now() + boundMs
        val src = try {
            open()
        } catch (t: Throwable) {
            return Outcome(null, false, "could not open the file (${t.javaClass.simpleName})", SafeLine.of(CallLines.LV_OPEN_FAILED, Arg.cls(t)))
        }
        try {
            val meter = CaptureLevelMeter(src.channels.coerceIn(1, 2), src.sampleRate)
            var bytes = 0L
            var cut = false
            var note = "whole file"
            var noteLine = SafeLine.of(CallLines.LV_WHOLE_FILE)
            while (true) {
                if (now() >= deadline) { cut = true; note = "stopped at the ${boundMs / 1000} s bound"; noteLine = SafeLine.of(CallLines.LV_BOUND, Arg.seconds(boundMs / 1000)); break }
                val chunk = try {
                    src.next()
                } catch (t: Throwable) {
                    cut = true
                    note = "the decoder failed part-way (${t.javaClass.simpleName})"
                    noteLine = SafeLine.of(CallLines.LV_DECODER_FAILED, Arg.cls(t))
                    null
                } ?: break
                meter.accept(chunk, chunk.size)
                bytes += chunk.size
            }
            if (bytes == 0L) return Outcome(null, cut, if (cut) note else "the file decoded to nothing", if (cut) noteLine else SafeLine.of(CallLines.LV_NOTHING))
            val measured = meter.levels()
            val track = measured.track?.let { if (cut) it.markedTruncated() else it }
            return Outcome(
                measured.copy(
                    track = track, lossy = true,
                    // Exact-zero summaries mean nothing on a decoded file.
                    trailingZeroMs = CaptureLevels.NOT_MEASURED, recoveredZeroMs = CaptureLevels.NOT_MEASURED,
                ),
                cut, note, noteLine,
            )
        } finally {
            runCatching { src.close() }
        }
    }

    /**
     * A source over a local file; the descriptor is owned by the source and closed with it (or here, on a failed open).
     * The first [skipFrames] encoded frames are passed over without decoding them.
     */
    fun openFile(file: java.io.File, skipFrames: Int = 0): MediaSource {
        val pfd = android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        var opened = false
        try {
            val source = MediaSource.open(pfd.fileDescriptor, pfd, skipFrames)
            opened = true
            return source
        } finally {
            if (!opened) runCatching { pfd.close() }
        }
    }

    /** Moves [frames] encoded frames on, one by one: a seek by time may land beside the frame, a count cannot. */
    internal fun MediaExtractor.passOver(frames: Int) = repeat(frames) {
        if (!advance()) throw java.io.IOException("the recording has fewer frames than asked")
    }

    /** A source over a document [uri] (the published recording). */
    fun openUri(context: android.content.Context, uri: android.net.Uri): MediaSource {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw java.io.IOException("the recording could not be opened")
        var opened = false
        try {
            val source = MediaSource.open(pfd.fileDescriptor, pfd)
            opened = true
            return source
        } finally {
            if (!opened) runCatching { pfd.close() }
        }
    }

    /** [PcmSource] over a real file: MediaExtractor + the platform decoder, every wait bounded. */
    class MediaSource private constructor(
        private val extractor: MediaExtractor,
        private val decoder: MediaCodec,
        override val channels: Int,
        override val sampleRate: Int,
        private val owned: java.io.Closeable?,
    ) : PcmSource {
        private val info = MediaCodec.BufferInfo()
        private var inputDone = false
        private var outputDone = false

        override fun next(): ByteArray? {
            if (outputDone) return null
            val deadline = System.nanoTime() / 1_000_000L + STEP_MS
            while (System.nanoTime() / 1_000_000L < deadline) {
                if (!inputDone) {
                    val i = decoder.dequeueInputBuffer(WAIT_US)
                    if (i >= 0) {
                        val buf = decoder.getInputBuffer(i) ?: throw IllegalStateException("no input buffer")
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(i, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(i, 0, n, extractor.sampleTime.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }
                val o = decoder.dequeueOutputBuffer(info, WAIT_US)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = decoder.outputFormat
                    if (f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) != android.media.AudioFormat.ENCODING_PCM_16BIT) {
                        throw IllegalStateException("decoder output is not PCM-16")
                    }
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT) && f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != channels) {
                        throw IllegalStateException("decoder changed the channel count")
                    }
                    // An implicit-SBR AAC stream decodes at another rate than its container says (round 5): the windows would be
                    // the wrong length, so the record is not measured rather than mis-timed.
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE) && f.getInteger(MediaFormat.KEY_SAMPLE_RATE) != sampleRate) {
                        throw IllegalStateException("decoder changed the sample rate")
                    }
                    continue
                }
                if (o < 0) continue
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val out = ByteArray(info.size.coerceAtLeast(0))
                if (out.isNotEmpty()) {
                    val b = decoder.getOutputBuffer(o) ?: throw IllegalStateException("no output buffer")
                    b.position(info.offset)
                    b.get(out, 0, out.size)
                }
                decoder.releaseOutputBuffer(o, false)
                if (eos) outputDone = true
                if (out.isNotEmpty()) return out
                if (eos) return null
            }
            throw java.util.concurrent.TimeoutException("the decoder gave nothing for $STEP_MS ms")
        }

        /** Bounded (round 5): a wedged codec's stop/release cannot hold the decode; TIMEOUT MEANING: left to end on its own. */
        override fun close() {
            com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.LEVEL_DECODE_CLOSE, CLOSE_BOUND_MS) {
                runCatching { decoder.stop() }
                runCatching { decoder.release() }
                runCatching { extractor.release() }
                runCatching { owned?.close() }
                true
            }
        }

        companion object {
            private const val STEP_MS = 5_000L
            private const val CLOSE_BOUND_MS = 2_000L
            private const val WAIT_US = 10_000L

            /** Opens [fd] (owned and closed by the source when [owned] is given). Throws when there is no audio track or no decoder. */
            fun open(fd: java.io.FileDescriptor, owned: java.io.Closeable?, skipFrames: Int = 0): MediaSource {
                val extractor = MediaExtractor()
                var decoder: MediaCodec? = null
                var ready = false
                try {
                    extractor.setDataSource(fd)
                    val track = (0 until extractor.trackCount).firstOrNull {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    } ?: throw IllegalStateException("no audio track")
                    extractor.selectTrack(track)
                    extractor.passOver(skipFrames)
                    val format = extractor.getTrackFormat(track)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("no mime")
                    val d = MediaCodec.createDecoderByType(mime)
                    decoder = d
                    d.configure(format, null, null, 0)
                    d.start()
                    val source = MediaSource(
                        extractor, d,
                        format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), format.getInteger(MediaFormat.KEY_SAMPLE_RATE), owned,
                    )
                    ready = true
                    return source
                } finally {
                    if (!ready) {
                        runCatching { decoder?.release() }
                        runCatching { extractor.release() }
                        runCatching { owned?.close() }
                    }
                }
            }
        }
    }
}
