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
 * without a delay, so it is read [delayFrames] earlier; from there on it already holds every delay the call used.
 */
internal class Opening(
    val rule: OpeningLine.Rule,
    val delayFrames: Int,
    private val changeAt: Long,
    val frames: Int,
    val swapFrames: Int,
    private val frameSamples: Int,
    private val blocks: List<ByteArray>,
) {

    /**
     * Writes all of it as PCM-16 with [channels] channels. Returns the first frame of the stretch to compare with the recording
     * (see [CheckRun]), or null when there is none.
     */
    fun writePcm(channels: Int, out: OutputStream): Int? {
        val stereo = ByteArray(CHUNK_FRAMES * 4)
        val mono = ByteArray(CHUNK_FRAMES * 2)
        val run = CheckRun()
        val swapEnd = swapFrames.toLong() * frameSamples
        for (from in 0 until frames step CHUNK_FRAMES) {
            val isSameAsRecorded = mixChunk(from, stereo)
            val (pcm, length) = if (channels == 2) stereo to stereo.size else mono to PcmDownmix.stereoToMono(stereo, stereo.size, mono)
            out.write(pcm, 0, length)
            run.accept(from, isSameAsRecorded && from + CHUNK_FRAMES <= swapEnd, pcm, length)
        }
        return run.loudest()
    }

    /** Mixes the chunk at [from] into [stereo], left near and right far. True = the recording holds the same sound here. */
    private fun mixChunk(from: Int, stereo: ByteArray): Boolean {
        var peak = 0
        for (i in 0 until CHUNK_FRAMES) {
            val frame = from + i
            val near = sample(frame, 0)
            val recorded = sample(frame, FAR_AT)
            val far = when {
                frame >= changeAt -> recorded
                frame < delayFrames -> 0
                else -> sample(frame - delayFrames, FAR_AT)
            }
            if (frame < changeAt) peak = max(peak, max(abs(far), abs(recorded)))
            put(stereo, 4 * i, near)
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
     * Finds the loudest [RUN_CHUNKS] chunks in a row that the recording and the corrected mix hold alike. The app compares their
     * decoded sound, because an encode that is one frame early or late looks right in every other way. Too quiet = no run.
     */
    private class CheckRun {
        private val powers = ArrayDeque<Double>()
        private var best = MIN_RUN_POWER
        private var bestFrom: Int? = null

        fun accept(from: Int, usable: Boolean, pcm: ByteArray, length: Int) {
            if (!usable) return powers.clear()
            var sum = 0.0
            for (at in 0 until length step 2) {
                val value = ((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)).toDouble()
                sum += value * value
            }
            powers.addLast(sum / (length / 2))
            if (powers.size > RUN_CHUNKS) powers.removeFirst()
            if (powers.size < RUN_CHUNKS) return
            val power = powers.average()
            if (power > best) { best = power; bestFrom = from - (RUN_CHUNKS - 1) * CHUNK_FRAMES }
        }

        fun loudest(): Int? = bestFrom
    }

    companion object {
        const val CHUNK_FRAMES = EchoAligner.CHUNK_FRAMES
        const val BLOCK_FRAMES = EchoAligner.SAMPLE_RATE
        const val FAR_AT = BLOCK_FRAMES * 2
        const val BLOCK_BYTES = FAR_AT * 2

        /** 400 ms. */
        const val RUN_CHUNKS = 20
        const val RUN_FRAMES = RUN_CHUNKS * CHUNK_FRAMES

        /** -50 dBFS, as a mean square of 16-bit samples. */
        private val MIN_RUN_POWER = 32_768.0 * 32_768.0 * 10.0.pow(-5.0)
    }
}
