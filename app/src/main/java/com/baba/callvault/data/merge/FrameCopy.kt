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
import com.baba.callvault.data.merge.MergeFormat.optInt
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * The one loop that copies encoded frames into a new container without decoding them, shared by [AudioSplit] and the
 * corrected start of an app call (`FrameSwap`, BabApps #698). The caller decides which frames go in and what time each gets.
 */
internal object FrameCopy {

    /** [count] frames of an opened recording, read from where [extractor] stands, after leaving out the first [skip]. */
    class Run(val extractor: MediaExtractor, val skip: Int, val count: Int)

    /**
     * Writes the frames of [runs], in order, to [output] as one track shaped like [format].
     *
     * A run that ends early is not an error here: the caller compares the count. A trailer that could not be written is not
     * told either, as before; a caller that needs the file whole must read it back.
     *
     * @param delaySamples   the encoder delay to put on the track, or null to leave the key out.
     * @param paddingSamples the same for the encoder padding.
     * @param timeOf         the time to write, from the frame's index in the OUTPUT and its own time in its source.
     * @return how many frames were written.
     */
    fun write(
        format: MediaFormat,
        delaySamples: Int?,
        paddingSamples: Int?,
        runs: List<Run>,
        output: FileDescriptor,
        timeOf: (index: Int, sampleUs: Long) -> Long,
    ): Int {
        val outFormat = trackFormat(format, delaySamples, paddingSamples)
        val muxer = MediaMuxer(output, MergeFormat.muxerFormatFor(format))
        val trackIndex = muxer.addTrack(outFormat)
        muxer.start()

        val capacity = format.optInt(MediaFormat.KEY_MAX_INPUT_SIZE, MergeFormat.FALLBACK_MAX_INPUT_SIZE)
            .coerceAtLeast(MergeFormat.FALLBACK_MAX_INPUT_SIZE)
        val buffer = ByteBuffer.allocate(capacity)
        val info = MediaCodec.BufferInfo()

        var total = 0
        try {
            for (run in runs) {
                val extractor = run.extractor
                var index = 0
                var written = 0
                while (written < run.count) {
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    if (index >= run.skip) {
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = timeOf(total, extractor.sampleTime)
                        info.flags = SampleFlags.toBufferFlags(extractor.sampleFlags)
                        muxer.writeSampleData(trackIndex, buffer, info)
                        written = Math.incrementExact(written)
                        total = Math.incrementExact(total)
                    }
                    index = Math.incrementExact(index)
                    if (!extractor.advance()) break
                }
            }
        } finally {
            runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
        return total
    }

    private fun trackFormat(format: MediaFormat, delaySamples: Int?, paddingSamples: Int?): MediaFormat =
        MediaFormat.createAudioFormat(
            format.getString(MediaFormat.KEY_MIME) ?: error("No mime"),
            format.optInt(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1),
            format.optInt(MediaFormat.KEY_CHANNEL_COUNT, 1)
        ).apply {
            // Carry every key the decoder needs (csd-0 above all — without the codec-specific
            // data the part is a file no decoder will open).
            copyKeysFrom(format)
            delaySamples?.let { setInteger(MediaFormat.KEY_ENCODER_DELAY, it) }
            paddingSamples?.let { setInteger(MediaFormat.KEY_ENCODER_PADDING, it) }
        }

    /** Copies the keys a muxed audio track needs that [MediaFormat.createAudioFormat] does not set. */
    private fun MediaFormat.copyKeysFrom(source: MediaFormat) {
        listOf("csd-0", "csd-1", "csd-2").forEach { key ->
            if (source.containsKey(key)) setByteBuffer(key, source.getByteBuffer(key))
        }
        listOf(MediaFormat.KEY_BIT_RATE, MediaFormat.KEY_MAX_INPUT_SIZE, MediaFormat.KEY_AAC_PROFILE)
            .forEach { key -> if (source.containsKey(key)) setInteger(key, source.getInteger(key)) }
    }
}
