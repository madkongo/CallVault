/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * How late the far voice is mixed in an app call's opening, before the live line-up moved it (BabApps #698, design D22 to D24).
 * One delay does not fit all of it: the phone can change its own while the other person pauses, so each spoken stretch of the
 * far side is looked for in the mic by itself. One that is not clearly heard there takes its nearest neighbour's delay, and
 * without a neighbour the live line-up's, [Opening.delayFrames].
 */
internal class OpeningDelays private constructor(private val steps: List<Step>, val used: Used) {

    /** From output frame [from] on, the far side is mixed [delay] frames late. */
    private class Step(val from: Int, val delay: Int)

    /**
     * What is told of it: the far side's stretches, how many were reached before [MEASURE_MS] was over and how many of those
     * were heard in the mic, then how many different delays the mix uses, with the shortest and the longest.
     */
    data class Used(val stretches: Int, val tried: Int, val heard: Int, val delays: Int, val minMs: Long, val maxMs: Long)

    /** The delay of output frame [frame], for frames before the change only. */
    fun at(frame: Int): Int {
        var i = steps.size - 1
        while (steps[i].from > frame) i--
        return steps[i].delay
    }

    /** A spoken stretch of the far side, frames [from] until [to], and the delay it was heard at or was given; null = not heard. */
    private data class Stretch(val from: Int, val to: Int, val delay: Int? = null)

    companion object {
        /** 200 ms: a pause this long ends a stretch, and a shorter stretch is not measured. */
        private const val PAUSE_CHUNKS = 10
        private const val MIN_STRETCH_FRAMES = PAUSE_CHUNKS * Opening.CHUNK_FRAMES

        /**
         * 100 ms: the most a stretch may differ from the live delay. So two of them are never further apart than the pause between
         * them is long, and there is always a quiet place to change.
         */
        private const val MAX_OFF_FRAMES = MIN_STRETCH_FRAMES / 2

        /** 1 ms: closer than this is the same delay. */
        private const val SAME_FRAMES = EchoAligner.SAMPLE_RATE / 1_000

        /** No stretch is begun later than this after the first: the app waits for the answer. */
        private const val MEASURE_MS = 1_500L

        /** How like the mic a stretch must be, how far above the next best delay, and how far above the live delay to leave it. */
        private const val MIN_LIKENESS = 0.4
        private const val MIN_OVER_NEXT = 1.5
        private const val MIN_OVER_LIVE = 0.2

        /** Measured at 8 kHz, between 20 and 500 ms like the live line-up. At most 65,536 points: 7.6 s of a stretch and 500 ms. */
        private const val DECIMATE = 6
        private const val RATE_8K = EchoAligner.SAMPLE_RATE / DECIMATE
        private const val MIN_LAG = RATE_8K / 50
        private const val MAX_LAG = RATE_8K / 2
        private const val MAX_SAMPLES = RATE_8K * 76 / 10
        private const val NEXT_BEST_AWAY = RATE_8K / 100
        private const val SAME_LAG = RATE_8K / 1_000

        fun of(opening: Opening, nowMs: () -> Long): OpeningDelays {
            val live = opening.delayFrames
            val end = opening.framesBeforeChange
            val found = stretchesOf(opening, end)
            val measured = ArrayList<Stretch>()
            val startedAt = nowMs()
            var last = live
            for (stretch in found) {
                if (nowMs() - startedAt >= MEASURE_MS) break
                // Within 1 ms of the one before it is the same delay: rounding is no move.
                val delay = delayOf(opening, stretch)?.let { if (abs(it - last) <= SAME_FRAMES) last else it }
                if (delay != null) last = delay
                measured += stretch.copy(delay = delay?.let { reachesOr(stretch, it, live, end) })
            }
            val heard = measured.filter { it.delay != null }
            val known = heard + Stretch(end, end, live)
            val planned = found.mapIndexed { i, stretch ->
                val delay = measured.getOrNull(i)?.delay ?: known.minBy { max(it.from - stretch.to, stretch.from - it.to) }.delay!!
                stretch.copy(delay = reachesOr(stretch, delay, live, end))
            }
            val steps = stepsOf(planned, live)
            val delays = steps.filter { it.from < end || it.from == 0 }.map { it.delay }.distinct()
            val used = Used(found.size, measured.size, heard.size, delays.size, OpeningHold.millis(delays.min().toLong()), OpeningHold.millis(delays.max().toLong()))
            return OpeningDelays(steps, used)
        }

        /** [delay], but the [live] one when the stretch would sound past the change with either: from there on the recording has that. */
        private fun reachesOr(stretch: Stretch, delay: Int, live: Int, end: Int): Int = if (stretch.to + max(delay, live) > end) live else delay

        /** The delay changes midway through the pause as it is heard: after the end of one stretch and before the start of the next, on both delays. */
        private fun stepsOf(planned: List<Stretch>, live: Int): List<Step> {
            val first = Step(0, planned.firstOrNull()?.delay ?: live)
            return listOf(first) + planned.zipWithNext().filter { (a, b) -> a.delay != b.delay }.map { (a, b) ->
                val earliest = a.to + max(a.delay!!, b.delay!!)
                val latest = b.from + min(a.delay, b.delay)
                Step((earliest + latest) / 2, b.delay)
            }
        }

        private fun stretchesOf(opening: Opening, end: Int): List<Stretch> {
            val out = ArrayList<Stretch>()
            for (at in 0 until end step Opening.CHUNK_FRAMES) {
                if ((at until at + Opening.CHUNK_FRAMES).none { abs(opening.far(it)) >= EchoAligner.QUIET_PEAK }) continue
                val to = at + Opening.CHUNK_FRAMES
                val last = out.lastOrNull()
                if (last != null && at - last.to < PAUSE_CHUNKS * Opening.CHUNK_FRAMES) out[out.size - 1] = last.copy(to = to) else out += Stretch(at, to)
            }
            return out
        }

        /** Where in the mic [stretch] is clearly heard, in frames after the far side; the live delay when it is that; else null. */
        private fun delayOf(opening: Opening, stretch: Stretch): Int? {
            if (stretch.to - stretch.from < MIN_STRETCH_FRAMES) return null
            val like = likeness(opening, stretch)
            val best = (MIN_LAG..MAX_LAG).maxBy { like[it] }
            val next = (MIN_LAG..MAX_LAG).maxOf { if (abs(it - best) > NEXT_BEST_AWAY) like[it] else 0.0 }
            if (like[best] < MIN_LIKENESS || like[best] < MIN_OVER_NEXT * next) return null
            val live = opening.delayFrames
            val delay = best * DECIMATE
            if (abs(delay - live) <= SAME_FRAMES) return live
            if (abs(delay - live) > MAX_OFF_FRAMES) return null
            val liveLag = (live + DECIMATE / 2) / DECIMATE
            val atLive = (liveLag - SAME_LAG..liveLag + SAME_LAG).maxOf { like.getOrElse(it) { 0.0 } }
            return delay.takeIf { like[best] >= atLive + MIN_OVER_LIVE }
        }

        /** For each lag at 8 kHz, how like the stretch the mic is that much later: 0 = not at all, 1 = the same sound at any loudness. */
        private fun likeness(opening: Opening, stretch: Stretch): DoubleArray {
            val farSize = min((stretch.to - stretch.from) / DECIMATE, MAX_SAMPLES)
            val nearSize = min((opening.frames - stretch.from) / DECIMATE, farSize + MAX_LAG)
            val size = powerOfTwoFrom(farSize + MAX_LAG)
            val fRe = DoubleArray(size)
            val fIm = DoubleArray(size)
            val nRe = DoubleArray(size)
            val nIm = DoubleArray(size)
            fill(fRe, farSize) { opening.far(stretch.from + it) }
            fill(nRe, nearSize) { opening.near(stretch.from + it) }
            var farPower = 0.0
            for (i in 0 until farSize) farPower += fRe[i] * fRe[i]
            val nearPowerTo = DoubleArray(nearSize + 1)
            for (i in 0 until nearSize) nearPowerTo[i + 1] = nearPowerTo[i] + nRe[i] * nRe[i]

            Fft.transform(fRe, fIm, inverse = false)
            Fft.transform(nRe, nIm, inverse = false)
            for (k in 0 until size) {
                // near * conj(far)
                val re = nRe[k] * fRe[k] + nIm[k] * fIm[k]
                nIm[k] = nIm[k] * fRe[k] - nRe[k] * fIm[k]
                nRe[k] = re
            }
            Fft.transform(nRe, nIm, inverse = true)
            return DoubleArray(MAX_LAG + 1) { lag ->
                val nearPower = nearPowerTo[min(lag + farSize, nearSize)] - nearPowerTo[min(lag, nearSize)]
                abs(nRe[lag]) / sqrt(farPower * nearPower + 1.0)
            }
        }

        /** The first [size] samples at 8 kHz, each less the one before it, which takes out rumble. */
        private inline fun fill(to: DoubleArray, size: Int, sample: (Int) -> Int) {
            var before = 0.0
            for (i in 0 until size) {
                var sum = 0
                for (j in 0 until DECIMATE) sum += sample(i * DECIMATE + j)
                val now = sum.toDouble() / DECIMATE
                to[i] = now - before
                before = now
            }
        }

        private fun powerOfTwoFrom(size: Int): Int {
            var power = 1
            while (power < size) power = power shl 1
            return power
        }
    }
}
