/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import kotlin.math.log2
import kotlin.math.roundToInt

/**
 * How loud one recording plays (BabApps #689): an extra [boostPercent] over normal (0 to [MAX_BOOST_PERCENT], in steps of
 * [STEP_PERCENT]) and whether a quiet side is evened out. Playback only: no audio file is ever changed. [NORMAL] is
 * today's player, with no sound effect at all.
 */
data class PlaybackLevel(val boostPercent: Int = 0, val evenOut: Boolean = false) {

    val isNormal: Boolean get() = boostPercent == 0 && !evenOut

    companion object {
        const val MAX_BOOST_PERCENT = 200
        const val STEP_PERCENT = 10
        private const val MILLIBELS_PER_DOUBLING = 1000.0
        private const val SEPARATOR = '|'

        val NORMAL = PlaybackLevel()

        /** A level with [boostPercent] held inside 0..[MAX_BOOST_PERCENT] and snapped to the nearest step. */
        fun of(boostPercent: Int, evenOut: Boolean): PlaybackLevel = PlaybackLevel(snap(boostPercent), evenOut)

        fun snap(percent: Int): Int {
            val held = percent.coerceIn(0, MAX_BOOST_PERCENT)
            return ((held + STEP_PERCENT / 2) / STEP_PERCENT) * STEP_PERCENT
        }

        /**
         * The gain of +[percent] % in millibels, as heard loudness: 10 dB is about twice as loud, so +100 % is 1000 mB
         * (10 dB) and +200 % is 1585 mB. The first mapping, by amplitude, gave only 6 dB at +100 % and the owner heard no
         * change on the OP12 (2026-12-20); measured on cv-a15 it was applied exactly, just too small to hear.
         */
        fun gainMillibels(percent: Int): Int =
            if (percent <= 0) 0 else (MILLIBELS_PER_DOUBLING * log2(1.0 + percent / 100.0)).roundToInt()

        /** The stored form, "<boost>|<0 or 1>". */
        fun encode(level: PlaybackLevel): String = "${level.boostPercent}$SEPARATOR${if (level.evenOut) 1 else 0}"

        /** The level a stored text holds, or null when it is not one this build wrote (then it is treated as normal). */
        fun decode(text: String): PlaybackLevel? {
            val parts = text.split(SEPARATOR)
            if (parts.size != 2) return null
            val boost = parts[0].toIntOrNull() ?: return null
            if (boost !in 0..MAX_BOOST_PERCENT || boost % STEP_PERCENT != 0) return null
            val even = when (parts[1]) { "0" -> false; "1" -> true; else -> return null }
            return PlaybackLevel(boost, even)
        }
    }
}
