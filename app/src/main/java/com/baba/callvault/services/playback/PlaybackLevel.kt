/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.playback

import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.roundToInt

/**
 * How loud one recording plays (BabApps #689): a volume of [volumePercent] (0 to [MAX_PERCENT], in steps of
 * [STEP_PERCENT]; [NORMAL_PERCENT] is normal, 0 is silent) and whether a quiet side is evened out. Playback only: no audio
 * file is ever changed. [NORMAL] is today's player, with no sound effect at all.
 *
 * The percent is heard loudness, not amplitude: below normal the player's own volume is turned down ([playerVolume]),
 * above normal a LoudnessEnhancer adds [gainMillibels], so 200 % is about twice as loud (10 dB per doubling of loudness).
 * With even out on, the whole level is instead the compressor's output gain ([evenOutGainDb]), after the compression that
 * would otherwise flatten it: the player stays at full volume (silent at 0 %) and no LoudnessEnhancer is used.
 */
data class PlaybackLevel(val volumePercent: Int = NORMAL_PERCENT, val evenOut: Boolean = false) {

    val isNormal: Boolean get() = volumePercent == NORMAL_PERCENT && !evenOut

    /** Whether this level needs a sound effect on the player's session (a boost above normal, or even out). */
    val needsEffects: Boolean get() = volumePercent > NORMAL_PERCENT || evenOut

    /**
     * The MediaPlayer volume, 0..1: (percent / 100)², so 50 % is about -12 dB (half as loud) and 0 % is silent; 1 at and
     * above normal. With even out on it is 1 above 0 %, because the level is then carried by [evenOutGainDb].
     */
    val playerVolume: Float
        get() = when {
            volumePercent <= 0 -> 0f
            evenOut -> 1f
            else -> quietShare(volumePercent)
        }

    /** The LoudnessEnhancer boost above normal in millibels; 0 at or below normal, and 0 with even out on. See [Companion.gainMillibels]. */
    val boostMillibels: Int get() = if (evenOut) 0 else gainMillibels(volumePercent)

    /** The whole level in dB, for the even-out compressor's output gain: see [Companion.levelDb]. */
    val evenOutGainDb: Float get() = levelDb(volumePercent)

    companion object {
        const val NORMAL_PERCENT = 100
        const val MAX_PERCENT = 200
        const val STEP_PERCENT = 10
        /** The gain at [MAX_PERCENT]: 15.85 dB, the strongest boost (the same as the first scale's maximum). */
        private const val MILLIBELS_PER_DOUBLING = 1585.0
        /** The quietest level carried as gain, in dB; 0 % itself is silenced by the player. */
        const val LEVEL_FLOOR_DB = -60f
        private const val DB_PER_DECADE = 20f
        private const val MILLIBELS_PER_DB = 100f
        private const val SEPARATOR = '|'
        private const val V2_PREFIX = "v2:"

        val NORMAL = PlaybackLevel()

        /** A level with [volumePercent] held inside 0..[MAX_PERCENT] and snapped to the nearest step. */
        fun of(volumePercent: Int, evenOut: Boolean): PlaybackLevel = PlaybackLevel(snap(volumePercent), evenOut)

        fun snap(percent: Int): Int {
            val held = percent.coerceIn(0, MAX_PERCENT)
            return ((held + STEP_PERCENT / 2) / STEP_PERCENT) * STEP_PERCENT
        }

        /**
         * The LoudnessEnhancer gain of a [percent] volume, in millibels: 1585 × log2(percent / 100), so 200 % = 1585 mB and
         * 150 % ≈ 927 mB; 0 at or below normal. The label is relative loudness, not amplitude: the owner heard +200 % on the
         * old scale as louder but "not double" (OP12, 2026-12-21), and 0 % read as normal, not silent.
         */
        fun gainMillibels(percent: Int): Int =
            if (percent <= NORMAL_PERCENT) 0 else (MILLIBELS_PER_DOUBLING * log2(percent / NORMAL_PERCENT.toDouble())).roundToInt()

        /**
         * A [percent] volume as one gain in dB: the boost above normal ([gainMillibels] / 100, so 200 % = 15.85 dB), and
         * below normal the player volume's own drop, 20 × log10((percent / 100)²), so 50 % ≈ -12.04 dB; 0 at normal,
         * never below [LEVEL_FLOOR_DB].
         */
        fun levelDb(percent: Int): Float = when {
            percent > NORMAL_PERCENT -> gainMillibels(percent) / MILLIBELS_PER_DB
            percent == NORMAL_PERCENT -> 0f
            percent <= 0 -> LEVEL_FLOOR_DB
            else -> (DB_PER_DECADE * log10(quietShare(percent))).coerceAtLeast(LEVEL_FLOOR_DB)
        }

        /** (percent / 100)² below normal, 1 at and above. */
        private fun quietShare(percent: Int): Float {
            if (percent >= NORMAL_PERCENT) return 1f
            val share = percent.coerceAtLeast(0) / NORMAL_PERCENT.toFloat()
            return share * share
        }

        /** The stored form, "v2:<volume>|<0 or 1>". */
        fun encode(level: PlaybackLevel): String =
            "$V2_PREFIX${level.volumePercent}$SEPARATOR${if (level.evenOut) 1 else 0}"

        /**
         * The level a stored text holds, or null when it is not one a build wrote (then it is treated as normal). The first
         * form, "<boost>|<0 or 1>" with a boost of 0..200 over normal, reads as volume 100 + boost, held at [MAX_PERCENT].
         */
        fun decode(text: String): PlaybackLevel? {
            if (text.startsWith(V2_PREFIX)) {
                val (volume, even) = parts(text.removePrefix(V2_PREFIX)) ?: return null
                return PlaybackLevel(volume, even)
            }
            val (boost, even) = parts(text) ?: return null
            return PlaybackLevel((NORMAL_PERCENT + boost).coerceAtMost(MAX_PERCENT), even)
        }

        /** "<percent>|<0 or 1>" with a percent of 0..[MAX_PERCENT] on a step, or null. */
        private fun parts(text: String): Pair<Int, Boolean>? {
            val parts = text.split(SEPARATOR)
            if (parts.size != 2) return null
            val percent = parts[0].toIntOrNull() ?: return null
            if (percent !in 0..MAX_PERCENT || percent % STEP_PERCENT != 0) return null
            val even = when (parts[1]) { "0" -> false; "1" -> true; else -> return null }
            return percent to even
        }
    }
}
