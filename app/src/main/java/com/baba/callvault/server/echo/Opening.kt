/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import com.baba.callvault.utils.PcmDownmix
import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

/**
 * The start of a finished app call as [OpeningWindow] kept it, ready to be mixed again with its far voice in place
 * (BabApps #698, design D5 and D17). Never changed after it is made.
 *
 * [blocks] hold one second each: the near side, then the far side as it was mixed. Before [changeAt] the far side was mixed
 * without a delay, so it is read as much earlier as [OpeningDelays] says; from there on it already holds every delay the call
 * used, the first of them [delayFrames].
 */
internal class Opening(
    val rule: OpeningLine.Rule,
    val delayFrames: Int,
    private val changeAt: Long,
    val frames: Int,
    val swapFrames: Int,
    private val blocks: List<ByteArray>,
) {

    /** How many frames were recorded before the live line-up moved the far side: all of them when it never did. */
    val framesBeforeChange: Int get() = minOf(changeAt, frames.toLong()).toInt()

    /** One sample of the mic, and one of the far side as it was mixed. */
    fun near(frame: Int): Int = sample(frame, 0)
    fun far(frame: Int): Int = sample(frame, FAR_AT)

    /**
     * Writes all of it as PCM-16 with [channels] channels, the far side in place by [delays]. Returns the first frame of
     * the stretch to compare with the recording (see [CheckRun]), or null when there is none.
     */
    fun writePcm(channels: Int, out: OutputStream, delays: OpeningDelays): Int? {
        val stereo = ByteArray(CHUNK_FRAMES * 4)
        val mono = ByteArray(CHUNK_FRAMES * 2)
        val run = CheckRun(changeAt)
        for (from in 0 until frames step CHUNK_FRAMES) {
            val isSameAsRecorded = mixChunk(from, stereo, delays)
            val (pcm, length) = if (channels == 2) stereo to stereo.size else mono to PcmDownmix.stereoToMono(stereo, stereo.size, mono)
            out.write(pcm, 0, length)
            run.accept(from, isSameAsRecorded, pcm, length)
        }
        return run.start()
    }

    /** Mixes the chunk at [from] into [stereo], left near and right far. True = the recording holds the same sound here. */
    private fun mixChunk(from: Int, stereo: ByteArray, delays: OpeningDelays): Boolean {
        var peak = 0
        for (i in 0 until CHUNK_FRAMES) {
            val frame = from + i
            val recorded = far(frame)
            val far = if (frame >= changeAt) recorded else (frame - delays.at(frame)).let { if (it < 0) 0 else far(it) }
            if (frame < changeAt) peak = max(peak, max(abs(far), abs(recorded)))
            put(stereo, 4 * i, near(frame))
            put(stereo, 4 * i + 2, far)
        }
        return peak < EchoAligner.QUIET_PEAK
    }

    private fun sample(frame: Int, side: Int): Int {
        val block = blocks[frame / BLOCK_FRAMES]
        val at = side + frame % BLOCK_FRAMES * 2
        return (block[at].toInt() and 0xFF) or (block[at + 1].toInt() shl 8)
    }

    private fun put(to: ByteArray, at: Int, value: Int) {
        to[at] = value.toByte()
        to[at + 1] = (value shr 8).toByte()
    }

    /**
     * Finds [RUN_CHUNKS] chunks in a row that the recording and the corrected mix hold alike. The app compares their decoded
     * sound, because an encode that is one frame early or late looks right in every other way. The loudest run after the change
     * wins (the copy ends 5 s after it): two encodes of faint noise can sound unlike although they are in place. The loudest one
     * before the change only counts when there is none after. Too quiet = no run.
     *
     * A decoder may put the sound out up to 2,048 samples late, so what is compared can begin just before the run: the chunk
     * before it must be alike too, and only the chunks that are compared whatever the decoder does are measured.
     */
    private class CheckRun(private val changeAt: Long) {
        private val powers = ArrayDeque<Double>()
        private val before = Loudest()
        private val after = Loudest()

        fun accept(from: Int, usable: Boolean, pcm: ByteArray, length: Int) {
            if (!usable) return powers.clear()
            powers.addLast(powerOf(pcm, length))
            if (powers.size > RUN_CHUNKS + 1) powers.removeFirst()
            if (powers.size <= RUN_CHUNKS) return
            val power = COMPARED_CHUNKS.sumOf { powers[1 + it] } / COMPARED_CHUNKS.count()
            val start = from - (RUN_CHUNKS - 1) * CHUNK_FRAMES
            (if (start - CHUNK_FRAMES >= changeAt) after else before).offer(start, power)
        }

        private fun powerOf(pcm: ByteArray, length: Int): Double {
            var sum = 0.0
            for (at in 0 until length step 2) {
                val value = ((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)).toDouble()
                sum += value * value
            }
            return sum / (length / 2)
        }

        fun start(): Int? = after.start ?: before.start
    }

    /** The loudest run it was offered; null while none was loud enough. */
    private class Loudest {
        private var power = MIN_RUN_POWER
        var start: Int? = null
            private set

        fun offer(start: Int, power: Double) {
            if (power <= this.power) return
            this.power = power
            this.start = start
        }
    }

    companion object {
        const val CHUNK_FRAMES = EchoAligner.CHUNK_FRAMES
        const val BLOCK_FRAMES = EchoAligner.SAMPLE_RATE
        const val FAR_AT = BLOCK_FRAMES * 2
        const val BLOCK_BYTES = FAR_AT * 2

        /** 400 ms. */
        const val RUN_CHUNKS = 20
        const val RUN_FRAMES = RUN_CHUNKS * CHUNK_FRAMES

        /** The run's chunks that are compared at every decoder lateness from 0 to 2,048 samples. */
        private val COMPARED_CHUNKS = 2..15

        /** -50 dBFS, as a mean square of 16-bit samples. */
        private val MIN_RUN_POWER = 32_768.0 * 32_768.0 * 10.0.pow(-5.0)
    }
}
