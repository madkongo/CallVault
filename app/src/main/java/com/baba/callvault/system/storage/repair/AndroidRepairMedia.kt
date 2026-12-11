/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import com.baba.callvault.services.recording.PlayableFile
import java.io.File
import java.nio.ByteBuffer

/**
 * The real [RepairMedia]: MediaCodec (AAC decoder), MediaMuxer (MP4), MediaExtractor, [PlayableFile]. Runs only on the repair
 * worker's thread, never on the main thread or the call path. Every codec wait has a deadline; every codec, muxer and extractor
 * is released on every exit.
 */
class AndroidRepairMedia : RepairMedia {

    override fun playable(file: File): Boolean = PlayableFile.check(file)

    override fun decodeCheck(
        frames: RepairMedia.Frames, count: Int, rate: Int, channels: Int, csd: ByteArray, shouldStop: () -> Boolean,
    ): RepairMedia.DecodeCheck {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        }
        val codec = runCatching { MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC) }
            .getOrElse { return RepairMedia.DecodeCheck(count, 0, 0, 0) }
        var errors = 0
        var good = 0
        var outRate = rate
        var outChannels = channels
        val info = MediaCodec.BufferInfo()
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            fun drain(waitUs: Long): Boolean { // false at EOS
                val idx = codec.dequeueOutputBuffer(info, waitUs)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> codec.outputFormat.let {
                        outRate = it.getInteger(MediaFormat.KEY_SAMPLE_RATE); outChannels = it.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    idx >= 0 -> {
                        if (info.size > 0) {
                            if (info.size == SAMPLES_PER_FRAME * outChannels * BYTES_PER_SAMPLE) good++ else errors++
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return false
                    }
                }
                return true
            }
            for (i in 0 until count) {
                if (i % STOP_EVERY == 0 && shouldStop()) return RepairMedia.DecodeCheck(errors, good, outRate, outChannels, stopped = true)
                val bytes = frames.read(i)
                val deadline = SystemClock.elapsedRealtime() + FRAME_DEADLINE_MS
                var input = codec.dequeueInputBuffer(WAIT_US)
                while (input < 0 && SystemClock.elapsedRealtime() < deadline) { drain(0); input = codec.dequeueInputBuffer(WAIT_US) }
                if (input < 0) return RepairMedia.DecodeCheck(errors + (count - i), good, outRate, outChannels)
                codec.getInputBuffer(input)!!.apply { clear(); put(bytes) }
                codec.queueInputBuffer(input, 0, bytes.size, i * 1024L * 1_000_000L / rate, 0)
                drain(0)
            }
            val deadline = SystemClock.elapsedRealtime() + EOS_DEADLINE_MS
            var input = codec.dequeueInputBuffer(WAIT_US)
            while (input < 0 && SystemClock.elapsedRealtime() < deadline) { drain(0); input = codec.dequeueInputBuffer(WAIT_US) }
            if (input >= 0) codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            while (SystemClock.elapsedRealtime() < deadline && drain(WAIT_US)) Unit
        } catch (e: MediaCodec.CodecException) {
            errors++
        } catch (e: IllegalStateException) {
            errors++
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        return RepairMedia.DecodeCheck(errors, good, outRate, outChannels)
    }

    override fun mux(
        out: File, frames: RepairMedia.Frames, count: Int, ptsUs: (Int) -> Long, rate: Int, channels: Int, csd: ByteArray, shouldStop: () -> Boolean,
    ): Boolean {
        val muxer = runCatching { MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) }.getOrElse { return false }
        var started = false
        return try {
            val track = muxer.addTrack(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                },
            )
            muxer.start()
            started = true
            val info = MediaCodec.BufferInfo()
            for (i in 0 until count) {
                if (i % STOP_EVERY == 0 && shouldStop()) return false
                val bytes = frames.read(i)
                info.set(0, bytes.size, ptsUs(i), MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(track, ByteBuffer.wrap(bytes), info)
            }
            muxer.stop()
            started = false
            true
        } catch (e: IllegalStateException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        } finally {
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    override fun readBack(file: File, wanted: IntArray): RepairMedia.ReadBack? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.path)
            if (ex.trackCount != 1) return null
            val f = ex.getTrackFormat(0)
            val csd = f.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } } ?: ByteArray(0)
            ex.selectTrack(0)
            val want = wanted.toHashSet()
            val got = HashMap<Int, ByteArray>()
            val buf = ByteBuffer.allocate(64 * 1024)
            var n = 0
            while (n < MAX_SAMPLES) {
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                if (n in want) got[n] = ByteArray(size).also { buf.position(0); buf.get(it) }
                n++
                if (!ex.advance()) break
            }
            RepairMedia.ReadBack(n, f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), csd) { got[it] }
        } catch (e: java.io.IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: IllegalStateException) {
            null
        } finally {
            runCatching { ex.release() }
        }
    }

    private companion object {
        const val SAMPLES_PER_FRAME = 1024
        const val BYTES_PER_SAMPLE = 2
        const val STOP_EVERY = 500
        const val WAIT_US = 10_000L
        const val FRAME_DEADLINE_MS = 2_000L
        const val EOS_DEADLINE_MS = 3_000L
        /** Over 24 h of 48 kHz AAC: a bound, never reached by a real file. */
        const val MAX_SAMPLES = 4_300_000
    }
}
