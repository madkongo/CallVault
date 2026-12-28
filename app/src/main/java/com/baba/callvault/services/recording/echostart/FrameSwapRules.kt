/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import com.baba.callvault.system.storage.repair.Mp4BoxWalk
import com.baba.callvault.utils.safelog.LogKeyed
import kotlin.math.log10

/**
 * What [FrameSwap] decides, without any Android codec, so each decision has a plain unit test (BabApps #698, design D10 and
 * D16). Every doubt is a [Refusal], and a refusal means: keep the recording as it is.
 */
internal object FrameSwapRules {

    /** Why the opening was not swapped, or why the swapped file must not replace the original. */
    enum class Refusal { FORMAT, CODEC_DATA, FRAME_COUNT, FIRST_TIME, FRAME_TIME, FRAME_BYTES, DURATION, ENCODER_DELAY, LEVEL, PAGE }

    /** How the new file was made: as bytes, all but the swapped pages ([OggSwap]), or every frame through a muxer. */
    enum class Copy(override val logKey: String) : LogKeyed { PAGES("pages"), FRAMES("frames") }

    /** The new file: how it was made, and why it must not be used (null = it may be checked). */
    data class Written(val refusal: Refusal?, val copy: Copy)

    enum class Codec(val mime: String, val frameSamples: Int) {
        OPUS("audio/opus", 960),
        AAC("audio/mp4a-latm", 1024),
    }

    /** What an opened recording says about itself. */
    data class Shape(val mime: String?, val sampleRate: Int, val channels: Int)

    /** What a container says about its one track. */
    data class Container(val shape: Shape, val durationUs: Long, val delaySamples: Int, val paddingSamples: Int)

    /** A stretch of the new file: at most [count] frames from one source, after leaving out its first [skip]. */
    data class Stretch(val fromOpening: Boolean, val skip: Int, val count: Int)

    const val SAMPLE_RATE = 48_000

    fun codecOf(mime: String?): Codec? = Codec.entries.firstOrNull { it.mime == mime }

    /** May the first [swapFrames] frames of [original] come from [opening]? Null = yes. */
    fun refusal(original: Shape, opening: Shape, openingFrames: Int, swapFrames: Int): Refusal? = when {
        codecOf(original.mime) == null || original.sampleRate != SAMPLE_RATE || original != opening -> Refusal.FORMAT
        swapFrames < 1 || openingFrames < swapFrames -> Refusal.FRAME_COUNT
        else -> null
    }

    /** Can [written] frames be the whole new file? Whether they are as many as the original's is the read-back's question. Null = yes. */
    fun writtenRefusal(written: Int, openingFrames: Int, swapFrames: Int): Refusal? = when {
        written < swapFrames -> Refusal.FRAME_COUNT
        // Every frame is swapped only when both encodes heard the whole call, so a different count means another frame grid.
        written == swapFrames && openingFrames != swapFrames -> Refusal.FRAME_COUNT
        else -> null
    }

    /** Where each frame of the new file comes from: the opening first, then the original from the same frame on, to its end. */
    fun stretches(swapFrames: Int): List<Stretch> = listOf(
        Stretch(fromOpening = true, skip = 0, count = swapFrames),
        Stretch(fromOpening = false, skip = swapFrames, count = Int.MAX_VALUE),
    )

    /**
     * The time to write for each frame of the new file, from its index and the time its source gave it. Null when an Opus file's
     * first page could not be read.
     *  - AAC: the original's own time. Some encoders do not stamp on the 1,024-sample grid, so an index gives other times. The
     *    swapped frames take theirs from [originalTimes]; after them the copied frame brings its own. A negative first time stays:
     *    it is what makes the MP4 writer create the edit list again.
     *  - Opus: from the index and the first page's granule. The times as read are already less the pre-skip and cut off at 0.
     */
    fun writtenTimes(codec: Codec, originalTimes: LongArray, firstGranule: Long?): ((index: Int, sampleUs: Long) -> Long)? =
        when (codec) {
            Codec.AAC -> ({ index, sampleUs -> if (index < originalTimes.size) originalTimes[index] else sampleUs })
            Codec.OPUS -> opusFirstTimeUs(firstGranule)?.let { firstUs -> { index: Int, _: Long -> firstUs + index * OPUS_FRAME_US } }
        }

    /** Rounded UP, because the Ogg writer cuts the fraction off when it turns the time back into a granule. */
    fun opusFirstTimeUs(granule: Long?): Long? =
        granule?.takeIf { it >= 0 }?.let { (it * MICROS + SAMPLE_RATE - 1) / SAMPLE_RATE }

    /** The granule position of an Ogg file's third page, its first audio page (pages 1 and 2 are the headers); null if unreadable. */
    fun firstAudioGranule(read: Mp4BoxWalk.ReadAt): Long? {
        var at = 0L
        repeat(HEADER_PAGES) { at += oggPageSize(read, at) ?: return null }
        oggPageSize(read, at) ?: return null
        val field = ByteArray(8)
        if (read.read(at + GRANULE_AT, field, field.size) != field.size) return null
        return field.foldRight(0L) { byte, value -> (value shl 8) or (byte.toLong() and 0xFF) }
    }

    private fun oggPageSize(read: Mp4BoxWalk.ReadAt, at: Long): Long? {
        val head = ByteArray(PAGE_HEADER + MAX_SEGMENTS)
        val got = read.read(at, head, head.size)
        if (got < PAGE_HEADER || String(head, 0, 4, Charsets.ISO_8859_1) != "OggS") return null
        val segments = head[PAGE_HEADER - 1].toInt() and 0xFF
        if (got < PAGE_HEADER + segments) return null
        return PAGE_HEADER + segments + (0 until segments).sumOf { head[PAGE_HEADER + it].toLong() and 0xFF }
    }

    /** Does the new file's container say exactly what the original's says? Null = yes. */
    fun containerRefusal(original: Container, fixed: Container): Refusal? = when {
        original.shape != fixed.shape -> Refusal.FORMAT
        original.durationUs != fixed.durationUs -> Refusal.DURATION
        original.delaySamples != fixed.delaySamples || original.paddingSamples != fixed.paddingSamples -> Refusal.ENCODER_DELAY
        else -> null
    }

    /** One frame of the new file against the same frame of the original: same time always, same bytes outside the swap. */
    fun frameRefusal(index: Int, swapFrames: Int, originalUs: Long, fixedUs: Long, sameBytes: () -> Boolean): Refusal? = when {
        originalUs != fixedUs -> Refusal.FRAME_TIME
        index >= swapFrames && !sameBytes() -> Refusal.FRAME_BYTES
        else -> null
    }

    /**
     * Does the decoded swap sound as loud as the audio it was made from, second by second? A decoder may hand its audio back up
     * to [DECODER_LATE_SAMPLES] late, so the level may lie anywhere between that of [pcm] and of [pcmLate], the same audio that
     * much later, and [MAX_LEVEL_DIFFERENCE_DB] beyond. A second where both are at or under [QUIET_DBFS] is not judged. The last,
     * unfinished second is judged only when it is all there is. Null = yes.
     */
    fun levelRefusal(pcm: SecondLevels, pcmLate: SecondLevels, decoded: SecondLevels): Refusal? {
        val wanted = pcm.dbfs()
        val late = pcmLate.dbfs()
        val heard = decoded.dbfs()
        val judged = if (pcm.wholeSeconds > 0) pcm.wholeSeconds else wanted.size
        if (judged == 0) return Refusal.LEVEL
        val off = (0 until judged).any { i ->
            val low = minOf(wanted[i], late[i])
            val high = maxOf(wanted[i], late[i])
            high > QUIET_DBFS &&
                (i >= heard.size || heard[i] < low - MAX_LEVEL_DIFFERENCE_DB || heard[i] > high + MAX_LEVEL_DIFFERENCE_DB)
        }
        return if (off) Refusal.LEVEL else null
    }

    /**
     * The level of each second of PCM-16 audio, taken as a stream: only one number per second is kept. [lateSamples] of silence
     * come first, so the same audio can be measured as a late decoder would give it.
     */
    class SecondLevels(private val samplesPerSecond: Int, private val maxSamples: Long, lateSamples: Int = 0) {
        private val squares = ArrayList<Double>()
        private var samples = 0L

        init { repeat(lateSamples) { add(0.0) } }

        val isFull: Boolean get() = samples >= maxSamples
        val wholeSeconds: Int get() = (samples / samplesPerSecond).toInt()

        /** Takes the first [length] bytes of [pcm], little endian; anything past the limit is left out. */
        fun accept(pcm: ByteArray, length: Int) {
            for (at in 0 until length - 1 step 2) {
                add(((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)) / FULL_SCALE)
            }
        }

        private fun add(value: Double) {
            if (isFull) return
            if (samples % samplesPerSecond == 0L) squares.add(0.0)
            squares[squares.lastIndex] += value * value
            samples++
        }

        fun dbfs(): List<Double> = squares.mapIndexed { i, sum ->
            val count = minOf(samplesPerSecond.toLong(), samples - i.toLong() * samplesPerSecond)
            10 * log10(maxOf(sum / count, SILENCE_POWER))
        }
    }

    const val QUIET_DBFS = -50.0
    const val MAX_LEVEL_DIFFERENCE_DB = 6.0

    /** How late a decoder may hand its audio back, per channel: two AAC frames. */
    const val DECODER_LATE_SAMPLES = 2_048

    private const val MICROS = 1_000_000L
    private const val OPUS_FRAME_US = 20_000L
    private const val FULL_SCALE = 32_768.0
    private const val SILENCE_POWER = 1e-10 // -100 dBFS
    private const val HEADER_PAGES = 2
    private const val PAGE_HEADER = 27
    private const val MAX_SEGMENTS = 255
    private const val GRANULE_AT = 6
}
