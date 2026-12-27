/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import android.media.MediaExtractor
import android.media.MediaFormat
import com.baba.callvault.data.merge.FrameCopy
import com.baba.callvault.data.merge.MergeFormat
import com.baba.callvault.data.merge.MergeFormat.optInt
import com.baba.callvault.services.recording.ScrcpyLevelDecode
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Copy
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Refusal
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Written
import com.baba.callvault.system.storage.repair.Mp4BoxWalk
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Copies a finished app-call recording into a new file with its first frames taken from a second encode of the same stretch
 * (BabApps #698, design §7.1 stage 1). Both encoders cut their input into the same frames, so frame `j` of the opening covers
 * the same moment as frame `j` of the recording, and nothing after the swap is touched or encoded again.
 *
 * The recording itself is only ever read. [write] makes the new file and [check] says whether it may stand in for the original.
 * A returned [Refusal] and a throw (a file that cannot be read, a muxer that refuses) mean the same thing: keep the original.
 * Both ask `goOn` again and again while they work; it throws to stop them. Blocking: call them off the main thread.
 */
internal object FrameSwap {

    /**
     * Writes [fixed]: the first [swapFrames] frames from [opening], the rest from [original], timed like [original]. An Opus file
     * is copied by [OggSwap]; when that does not know how the file is built, [onDoubt] hears why before the slow copy begins.
     */
    fun write(
        original: File, opening: File, swapFrames: Int, fixed: File, goOn: () -> Unit = {}, onDoubt: (OggSwap.Doubt) -> Unit = {},
    ): Written {
        // The recording is not counted: a long call would be walked once more, and the copy and [check] both reach its last frame.
        val openingFrames = frameCount(opening)
        return withAudio(original) { from, format ->
            withAudio(opening) { new, newFormat ->
                val refusal = FrameSwapRules.refusal(shapeOf(format), shapeOf(newFormat), openingFrames, swapFrames)
                    ?: if (sameCodecData(format, newFormat)) null else Refusal.CODEC_DATA
                if (refusal != null) return Written(refusal, Copy.FRAMES)
                if (FrameSwapRules.codecOf(format.getString(MediaFormat.KEY_MIME)) == FrameSwapRules.Codec.OPUS) {
                    val doubt = OggSwap.write(original, opening, openingFrames, swapFrames, fixed, goOn) ?: return Written(null, Copy.PAGES)
                    onDoubt(doubt)
                }
                val runs = FrameSwapRules.stretches(swapFrames)
                    .map { FrameCopy.Run(if (it.fromOpening) new else from, it.skip, it.count) }
                Written(copy(original, swapFrames, format, runs, openingFrames, fixed, goOn), Copy.FRAMES)
            }
        }
    }

    private fun copy(
        original: File, swapFrames: Int, format: MediaFormat, runs: List<FrameCopy.Run>, openingFrames: Int, fixed: File, goOn: () -> Unit,
    ): Refusal? {
        val codec = FrameSwapRules.codecOf(format.getString(MediaFormat.KEY_MIME)) ?: return Refusal.FORMAT
        val granule = if (codec == FrameSwapRules.Codec.OPUS) firstAudioGranule(original) else null
        val times = firstTimes(original, swapFrames) ?: return Refusal.FRAME_COUNT
        val timeOf = FrameSwapRules.writtenTimes(codec, times, granule) ?: return Refusal.FIRST_TIME
        val written = RandomAccessFile(fixed, "rw").use { out ->
            out.setLength(0)
            FrameCopy.write(
                format,
                format.optInt(MediaFormat.KEY_ENCODER_DELAY).takeIf { it > 0 },
                format.optInt(MediaFormat.KEY_ENCODER_PADDING).takeIf { it > 0 },
                runs,
                out.fd,
            ) { index, sampleUs ->
                if (index % ASK_EVERY_FRAMES == 0) goOn()
                timeOf(index, sampleUs)
            }
        }
        return FrameSwapRules.writtenRefusal(written, openingFrames, swapFrames)
    }

    /** The times of the first [count] frames: only the swapped ones, so a long call costs no more. Null = it has fewer. */
    private fun firstTimes(file: File, count: Int): LongArray? = withAudio(file) { extractor, _ ->
        val times = LongArray(count)
        for (index in times.indices) {
            if (index > 0 && !extractor.advance()) return null
            times[index] = extractor.sampleTime
        }
        times
    }

    /**
     * Reads [fixed] back and compares it with [original] (design D10): the same container values, the same frame count, the same
     * time for every frame, the same bytes in every frame outside the swap, and a swap as loud as [pcm], the audio it was
     * encoded from (PCM-16, 48 kHz, as many channels as the recording). Null = [fixed] may replace [original].
     *
     * Of a [Copy.PAGES] only the swapped frames and the one after them are read as frames; [OggSwap.check] proves the rest.
     */
    fun check(original: File, fixed: File, swapFrames: Int, pcm: File, copy: Copy, goOn: () -> Unit = {}): Refusal? =
        withAudio(original) { a, formatA ->
            withAudio(fixed) { b, formatB ->
                FrameSwapRules.containerRefusal(containerOf(formatA), containerOf(formatB))
                    ?: (if (sameCodecData(formatA, formatB)) null else Refusal.CODEC_DATA)
                    ?: (if (copy == Copy.PAGES) OggSwap.check(original, fixed, swapFrames, goOn) else null)
                    ?: compareFrames(a, b, swapFrames, if (copy == Copy.PAGES) swapFrames + 1 else Int.MAX_VALUE, goOn)
                    ?: compareLevels(fixed, shapeOf(formatA), swapFrames, pcm, goOn)
            }
        }

    /** The first [count] frames of both files side by side, so a long call costs two buffers and not a list of frames. */
    private fun compareFrames(a: MediaExtractor, b: MediaExtractor, swapFrames: Int, count: Int, goOn: () -> Unit): Refusal? {
        val bufferA = ByteBuffer.allocate(MergeFormat.FALLBACK_MAX_INPUT_SIZE)
        val bufferB = ByteBuffer.allocate(MergeFormat.FALLBACK_MAX_INPUT_SIZE)
        var index = 0
        var sizeA = a.readSampleData(bufferA, 0)
        var sizeB = b.readSampleData(bufferB, 0)
        while (index < count && sizeA >= 0 && sizeB >= 0) {
            if (index % ASK_EVERY_FRAMES == 0) goOn()
            FrameSwapRules.frameRefusal(index, swapFrames, a.sampleTime, b.sampleTime) {
                sizeA == sizeB && bytes(bufferA, sizeA) == bytes(bufferB, sizeB)
            }?.let { return it }
            index++
            sizeA = if (a.advance()) a.readSampleData(bufferA, 0) else -1
            sizeB = if (b.advance()) b.readSampleData(bufferB, 0) else -1
        }
        return if (index == count || (sizeA < 0 && sizeB < 0)) null else Refusal.FRAME_COUNT
    }

    private fun bytes(buffer: ByteBuffer, size: Int): ByteBuffer = buffer.duplicate().apply { clear(); limit(size) }

    private fun compareLevels(fixed: File, shape: FrameSwapRules.Shape, swapFrames: Int, pcm: File, goOn: () -> Unit): Refusal? {
        val codec = FrameSwapRules.codecOf(shape.mime) ?: return Refusal.FORMAT
        val swapSamples = swapFrames.toLong() * codec.frameSamples * shape.channels
        val perSecond = FrameSwapRules.SAMPLE_RATE * shape.channels
        val wanted = FrameSwapRules.SecondLevels(perSecond, swapSamples)
        val wantedLate = FrameSwapRules.SecondLevels(perSecond, swapSamples, FrameSwapRules.DECODER_LATE_SAMPLES * shape.channels)
        FileInputStream(pcm).use { input ->
            val chunk = ByteArray(PCM_CHUNK_BYTES)
            var got = input.readChunk(chunk)
            while (got > 0 && !wanted.isFull) {
                wanted.accept(chunk, got)
                wantedLate.accept(chunk, got)
                got = input.readChunk(chunk)
            }
        }
        val heard = FrameSwapRules.SecondLevels(perSecond, swapSamples)
        ScrcpyLevelDecode.openFile(fixed).use { decoder ->
            var untilAsk = 0
            var chunk = decoder.next()
            while (chunk != null && !heard.isFull) {
                if (untilAsk <= 0) { goOn(); untilAsk = perSecond * 2 }
                untilAsk -= chunk.size
                heard.accept(chunk, chunk.size)
                chunk = decoder.next()
            }
        }
        return FrameSwapRules.levelRefusal(wanted, wantedLate, heard)
    }

    /** Fills [chunk] unless the file ends first, so a sample is never cut in half between two reads. */
    fun FileInputStream.readChunk(chunk: ByteArray): Int {
        var got = 0
        while (got < chunk.size) {
            val n = read(chunk, got, chunk.size - got)
            if (n < 0) break
            got += n
        }
        return got
    }

    private fun frameCount(file: File): Int = FileInputStream(file).use { MergeFormat.frameCount(it.fd) }

    private fun firstAudioGranule(file: File): Long? =
        RandomAccessFile(file, "r").use { FrameSwapRules.firstAudioGranule(Mp4BoxWalk.of(it)) }

    private inline fun <T> withAudio(file: File, block: (MediaExtractor, MediaFormat) -> T): T {
        val (extractor, format) = FileInputStream(file).use { MergeFormat.openAudio(it.fd) }
        try {
            return block(extractor, format)
        } finally {
            extractor.release()
        }
    }

    private fun shapeOf(format: MediaFormat) = FrameSwapRules.Shape(
        format.getString(MediaFormat.KEY_MIME),
        format.optInt(MediaFormat.KEY_SAMPLE_RATE),
        format.optInt(MediaFormat.KEY_CHANNEL_COUNT),
    )

    private fun containerOf(format: MediaFormat) = FrameSwapRules.Container(
        shapeOf(format),
        if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else -1L,
        format.optInt(MediaFormat.KEY_ENCODER_DELAY),
        format.optInt(MediaFormat.KEY_ENCODER_PADDING),
    )

    private fun sameCodecData(a: MediaFormat, b: MediaFormat): Boolean =
        listOf("csd-0", "csd-1", "csd-2").all { key -> codecData(a, key) == codecData(b, key) }

    private fun codecData(format: MediaFormat, key: String): ByteBuffer? =
        if (format.containsKey(key)) format.getByteBuffer(key)?.duplicate()?.apply { rewind() } else null

    /** About 10 s of sound. */
    private const val ASK_EVERY_FRAMES = 500
    private const val PCM_CHUNK_BYTES = 960 * 2 * 2
}
