/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkConstructor
import java.nio.ByteBuffer

/** Encoded frames without a codec: each frame is one byte that names it, and the time the container would give back. */
class FakeTrack(val format: MediaFormat, private val frames: List<Frame>) {

    data class Frame(val name: Int, val timeUs: Long)

    fun extractor(): MediaExtractor {
        var at = 0
        val extractor = mockk<MediaExtractor>()
        every { extractor.readSampleData(any(), any()) } answers {
            val buffer = firstArg<ByteBuffer>()
            if (at >= frames.size) -1 else {
                buffer.clear()
                buffer.put(0, frames[at].name.toByte())
                buffer.limit(1)
                1
            }
        }
        every { extractor.sampleTime } answers { frames.getOrNull(at)?.timeUs ?: -1L }
        every { extractor.sampleFlags } returns MediaExtractor.SAMPLE_FLAG_SYNC
        every { extractor.advance() } answers { at++; at < frames.size }
        justRun { extractor.release() }
        return extractor
    }

    companion object {
        /** Every [MediaMuxer] built from now on hands what it is given to the returned list. Undo with `unmockkAll()`. */
        fun captureMuxers(): List<Frame> {
            val written = ArrayList<Frame>()
            mockkConstructor(MediaMuxer::class)
            every { anyConstructed<MediaMuxer>().addTrack(any()) } returns 0
            justRun { anyConstructed<MediaMuxer>().start() }
            justRun { anyConstructed<MediaMuxer>().stop() }
            justRun { anyConstructed<MediaMuxer>().release() }
            every { anyConstructed<MediaMuxer>().writeSampleData(any(), any(), any()) } answers {
                written += Frame(secondArg<ByteBuffer>().get(0).toInt(), thirdArg<MediaCodec.BufferInfo>().presentationTimeUs)
            }
            return written
        }
    }
}
