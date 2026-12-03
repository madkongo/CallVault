/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A peak envelope on a fixed grid: one value (0..255) per [SwitchThresholds.ENVELOPE_HOP_MS] hop, each the peak of the 100 ms window that starts at the hop
 * (design r1.1 §2.2 condition 7, F5). Windows overlap, so a lag of one hop (20 ms) is a whole step of the grid and no sub-window guess is needed.
 * [startMs] is the BOOTTIME time of the first window.
 */
class Envelope(val startMs: Long, val values: IntArray) {
    companion object {
        /** The envelope of mono PCM that starts at [startMs] (BOOTTIME) at [rate] Hz. */
        fun fromPcm(samples: ShortArray, rate: Int, startMs: Long): Envelope {
            val hop = rate * SwitchThresholds.ENVELOPE_HOP_MS / 1000
            val win = rate * SwitchThresholds.ENVELOPE_WINDOW_MS / 1000
            val n = if (samples.size < win) 0 else (samples.size - win) / hop + 1
            val v = IntArray(n) { i ->
                var peak = 0
                for (j in i * hop until i * hop + win) peak = maxOf(peak, abs(samples[j].toInt()))
                (peak shr 7).coerceAtMost(255)
            }
            return Envelope(startMs, v)
        }

        fun toHex(e: Envelope): String = e.values.joinToString("") { "%02x".format(it) }

        fun fromHex(hex: String, startMs: Long): Envelope? {
            if (hex.length % 2 != 0) return null
            val v = IntArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toIntOrNull(16) ?: return null }
            return Envelope(startMs, v)
        }
    }
}

/** What the call's audio route says about echo: on the speaker the far side leaks into the mic and fools the correlation. */
enum class CallRoute { EARPIECE_OR_HEADSET, SPEAKER, UNREADABLE }

/** The near test's answer (design §2.2 condition 7). */
sealed class NearResult {
    /** r high: the live channel IS the far side, so the user's side is the one lost. NEAR_LOST: no switch; #416 judges it. */
    class LiveIsFar(val r: Double, val lagMs: Int) : NearResult()

    /** r low: the live channel is the near side, so the far side is the lost one. Used inside this call only (INFERRED), never stored. */
    class LiveIsNear(val r: Double, val lagMs: Int) : NearResult()

    /** Between the bounds, too little sound, too little overlap, or the best lag on the range's edge. No switch this round. */
    class Unsure(val why: String, val r: Double?, val lagMs: Int?) : NearResult()

    /** Speakerphone or an unreadable route: no guess at all. */
    class Unknown(val why: String) : NearResult()
}

object NearTest {
    private const val SOUND_VALUE = 8
    private const val MIN_OVERLAP_HOPS = 50

    /**
     * Correlates the sink's envelope with the live channel's over lags of +-[SwitchThresholds.NEAR_LAG_MAX_MS] (whole hops), takes the best r, and answers.
     * A positive lag means the live channel hears the sink's content that much LATER. Needs at least 2 s of sink sound.
     */
    fun run(sink: Envelope, live: Envelope, route: CallRoute): NearResult {
        if (route != CallRoute.EARPIECE_OR_HEADSET) return NearResult.Unknown(if (route == CallRoute.SPEAKER) "SPEAKER" else "ROUTE_UNREADABLE")
        val soundHops = sink.values.count { it >= SOUND_VALUE }
        if (soundHops * SwitchThresholds.ENVELOPE_HOP_MS < SwitchThresholds.PROBE_MIN_SINK_SOUND_MS) return NearResult.Unsure("LITTLE_SOUND", null, null)
        val hop = SwitchThresholds.ENVELOPE_HOP_MS
        val maxSteps = SwitchThresholds.NEAR_LAG_MAX_MS / hop
        val baseShift = -Math.round((live.startMs - sink.startMs).toDouble() / hop).toInt()
        val rs = DoubleArray(2 * maxSteps + 1) { k -> correlate(sink.values, live.values, baseShift + (k - maxSteps)) ?: Double.NaN }
        var bestK = -1
        // A tie goes to the lag nearest zero: a silent channel has r = 0 at every lag and must not read as "best on the edge".
        for (k in rs.indices) {
            if (rs[k].isNaN()) continue
            if (bestK < 0 || rs[k] > rs[bestK] + 1e-9 || (abs(rs[k] - rs[bestK]) <= 1e-9 && abs(k - maxSteps) < abs(bestK - maxSteps))) bestK = k
        }
        if (bestK < 0) return NearResult.Unsure("LITTLE_OVERLAP", null, null)
        val lagMs = (bestK - maxSteps) * hop
        val r = rs[bestK]
        val onEdge = bestK == 0 || bestK == rs.lastIndex
        return when {
            onEdge -> NearResult.Unsure("LAG_AT_EDGE", r, lagMs)
            r >= SwitchThresholds.NEAR_R_FAR -> NearResult.LiveIsFar(r, lagMs)
            r <= SwitchThresholds.NEAR_R_NEAR -> NearResult.LiveIsNear(r, lagMs)
            else -> NearResult.Unsure("BETWEEN_BOUNDS", r, lagMs)
        }
    }

    /** The lag with parabolic refinement between hops, for the log only (the edge test above uses whole steps). */
    fun refinedLagMs(sink: Envelope, live: Envelope): Double? {
        val hop = SwitchThresholds.ENVELOPE_HOP_MS
        val baseShift = -Math.round((live.startMs - sink.startMs).toDouble() / hop).toInt()
        val steps = SwitchThresholds.NEAR_LAG_MAX_MS / hop
        val rs = (-steps..steps).map { correlate(sink.values, live.values, baseShift + it) ?: return null }
        val k = rs.indices.maxByOrNull { rs[it] } ?: return null
        if (k == 0 || k == rs.lastIndex) return ((k - steps) * hop).toDouble()
        val d = rs[k - 1] - 2 * rs[k] + rs[k + 1]
        return if (d == 0.0) ((k - steps) * hop).toDouble() else ((k - steps) + 0.5 * (rs[k - 1] - rs[k + 1]) / d) * hop
    }

    /** Pearson r of a[i] against b[i + shift] over the overlap; null with too little overlap; 0.0 when either side has no variance. */
    private fun correlate(a: IntArray, b: IntArray, shift: Int): Double? {
        val from = maxOf(0, -shift)
        val to = minOf(a.size, b.size - shift)
        val n = to - from
        if (n < MIN_OVERLAP_HOPS) return null
        var sa = 0.0; var sb = 0.0
        for (i in from until to) { sa += a[i]; sb += b[i + shift] }
        val ma = sa / n; val mb = sb / n
        var cov = 0.0; var va = 0.0; var vb = 0.0
        for (i in from until to) { val x = a[i] - ma; val y = b[i + shift] - mb; cov += x * y; va += x * x; vb += y * y }
        if (va == 0.0 || vb == 0.0) return 0.0
        return cov / sqrt(va * vb)
    }
}
