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

/** [EncoderIo] over a real [MediaCodec] and [MediaMuxer]. One encoder thread uses it. */
class MediaEncoderIo(private val enc: MediaCodec, private val mux: MediaMuxer) : EncoderIo {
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
        track = mux.addTrack(enc.outputFormat) // the format carries the codec-specific data (CSD)
        mux.start()
    }

    override fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean) {
        if (toMuxer && !config && size > 0 && track >= 0) {
            val out = enc.getOutputBuffer(index)
            if (out != null) {
                out.position(info.offset)
                out.limit(info.offset + size)
                mux.writeSampleData(track, out, info)
            }
        }
        enc.releaseOutputBuffer(index, false)
    }

    override fun stopCodec() = enc.stop()
    override fun releaseCodec() = enc.release()
    override fun stopMuxer() = mux.stop()
    override fun releaseMuxer() = mux.release()
}
