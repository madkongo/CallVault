/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import kotlin.math.abs
import kotlin.math.sqrt

/** Whether two decoded stretches of the same sound sit at the same place (BabApps #698, design D17). */
internal object LagCheck {

    /** The best match: the original holds the opening's sound [lag] samples later, and how alike they are there (at most 1). */
    data class Match(val lag: Int, val likeness: Double) {
        val isInPlace: Boolean get() = abs(lag) <= IN_PLACE_SAMPLES && likeness >= MIN_LIKENESS
    }

    /** Compares over every lag up to [MAX_LAG] either way. Null when there is too little sound to compare. */
    fun best(opening: ShortArray, original: ShortArray): Match? {
        val end = minOf(opening.size, original.size) - MAX_LAG
        if (end - MAX_LAG < MIN_SAMPLES) return null
        val power = (MAX_LAG until end).sumOf { opening[it].toDouble() * opening[it] }
        if (power == 0.0) return null
        var best = Match(0, -1.0)
        for (lag in -MAX_LAG..MAX_LAG) {
            var both = 0.0
            var other = 0.0
            for (i in MAX_LAG until end) {
                val b = original[i + lag].toDouble()
                both += opening[i] * b
                other += b * b
            }
            val likeness = if (other == 0.0) 0.0 else both / sqrt(power * other)
            if (likeness > best.likeness) best = Match(lag, likeness)
        }
        return best
    }

    /** More than one encoded frame of either codec. */
    const val MAX_LAG = 1_200

    /** 1 ms. A frame is 960 or 1,024 samples, so an encode that is one frame off is far outside. */
    private const val IN_PLACE_SAMPLES = 48
    private const val MIN_SAMPLES = 4_800 // 100 ms
    private const val MIN_LIKENESS = 0.8
}
