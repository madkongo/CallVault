/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import kotlin.math.roundToInt

/**
 * Streaming linear resampler for interleaved PCM-16 little-endian (review C117, fix round).
 *
 * A handoff capture rebuilt at another sample rate would be written into an encoder built for the first rate and play at the
 * wrong speed. Linear interpolation is not hi-fi (it rolls off the top and aliases a little when going down), but it is
 * speech, it is rare, and the alternative was a call at the wrong speed or none. State carries across chunks, so the chunk
 * size never changes the result. Not thread-safe: one instance per stream.
 */
class PcmResampler(private val channels: Int, private val fromRate: Int, private val toRate: Int) {

    private val passThrough = fromRate == toRate
    private var prev: IntArray? = null

    /**
     * Position of the next output frame, in units of 1/[toRate] source frames after [prev] (or from the first frame, before
     * there is one). Whole numbers, so no rounding drift and the chunk size cannot change the result.
     */
    private var phase = 0L

    /** Resamples [len] bytes (whole frames; a trailing partial frame is ignored) and returns the output bytes. */
    fun process(src: ByteArray, len: Int): ByteArray {
        if (passThrough) return src.copyOf(len)
        val frames = len / (2 * channels)
        val havePrev = prev != null
        val total = frames + if (havePrev) 1 else 0
        if (total == 0) return ByteArray(0)
        fun sample(index: Int, c: Int): Int {
            if (havePrev && index == 0) return prev!![c]
            val f = if (havePrev) index - 1 else index
            val at = (f * channels + c) * 2
            return ((src[at].toInt() and 0xFF) or (src[at + 1].toInt() shl 8)).toShort().toInt()
        }
        val out = java.io.ByteArrayOutputStream((frames.toLong() * channels * 2 * toRate / fromRate).toInt() + 16)
        var p = phase
        val unit = toRate.toLong()
        while (p / unit + 1 <= total - 1) {
            val i = (p / unit).toInt()
            val frac = (p % unit).toDouble() / unit
            for (c in 0 until channels) {
                val v = (sample(i, c) * (1 - frac) + sample(i + 1, c) * frac).roundToInt().coerceIn(-32768, 32767)
                out.write(v and 0xFF)
                out.write((v shr 8) and 0xFF)
            }
            p += fromRate
        }
        prev = IntArray(channels) { sample(total - 1, it) }
        phase = p - (total - 1) * unit
        return out.toByteArray()
    }
}
