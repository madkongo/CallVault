/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.encoder

import android.media.MediaCodec
import android.media.MediaMuxer

/**
 * [EncoderIo] over a real [MediaCodec] and [MediaMuxer]. One encoder thread uses it.
 *
 * [journal] (G02-E §2b, E8): for AAC, the format block once the muxer starts; then for each sample the muxer ACCEPTED, a clock stamp
 * just before `writeSampleData` (at most once a second) and the size record only after it returned. Never for config, empty,
 * refused or dropped buffers. The journal never throws into the encoder; it is closed with the muxer.
 */
class MediaEncoderIo(
    private val enc: MediaCodec,
    private val mux: MediaMuxer,
    private val journal: com.baba.callvault.media.journal.JournalSink = com.baba.callvault.media.journal.JournalSink.None,
) : EncoderIo {
    private val info = MediaCodec.BufferInfo()
    private var track = -1

    override fun dequeueInput(timeoutUs: Long): Int = enc.dequeueInputBuffer(timeoutUs)

    override fun queueInput(index: Int, data: ByteArray, length: Int, ptsUs: Long) {
        val buf = enc.getInputBuffer(index) ?: throw IllegalStateException("no input buffer at $index")
        buf.clear()
        buf.put(data, 0, length)
        enc.queueInputBuffer(index, 0, length, ptsUs, 0)
    }

    override fun queueEos(index: Int) = enc.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)

    override fun dequeueOutput(timeoutUs: Long): OutputEvent {
        val idx = enc.dequeueOutputBuffer(info, timeoutUs)
        return when {
            idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> OutputEvent.FormatChanged
            idx == MediaCodec.INFO_TRY_AGAIN_LATER -> OutputEvent.TryAgain
            idx < 0 -> OutputEvent.Other
            else -> OutputEvent.Buffer(
                idx, info.size,
                config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0,
                eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0,
            )
        }
    }

    override fun startMuxer() {
        val format = enc.outputFormat
        track = mux.addTrack(format) // the format carries the codec-specific data (CSD)
        mux.start()
        journalFormat(format)
    }

    private fun journalFormat(format: android.media.MediaFormat) {
        runCatching {
            if (format.getString(android.media.MediaFormat.KEY_MIME) != android.media.MediaFormat.MIMETYPE_AUDIO_AAC) return
            val rate = format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
            val csd = format.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } } ?: return
            if (rate > 0) journal.format(rate, channels, csd, (1024L * 1_000_000L / rate).toInt())
        }
    }

    override fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean) {
        if (toMuxer && !config && size > 0 && track >= 0) {
            val out = enc.getOutputBuffer(index)
            if (out != null) {
                out.position(info.offset)
                out.limit(info.offset + size)
                journal.beforeSample()
                mux.writeSampleData(track, out, info)
                journal.afterSample(size, info.presentationTimeUs) // only after the muxer accepted it
            }
        }
        enc.releaseOutputBuffer(index, false)
    }

    override fun stopCodec() = enc.stop()
    override fun releaseCodec() = enc.release()
    override fun stopMuxer() = mux.stop()
    override fun releaseMuxer() {
        try { mux.release() } finally { journal.close() }
    }
}
