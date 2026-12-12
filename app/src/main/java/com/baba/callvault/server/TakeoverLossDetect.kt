/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Finds audio the recorder lost between the HAL and our reads (G02-D2, design §3.4, R5-M3), with the measure the OP9 already proved:
 * [RingOverrunLedger]'s. A capture is a real-time producer, so frames the clock says should have arrived and did not, beyond what the
 * ring itself still holds, are gone.
 *
 * Why not `AudioRecord.getTimestamp` frame positions (the design's first choice): RingOverrunLedger's KDoc records that, measured on the
 * OP9 on 2026-09-05 with a forced 500 ms stall, `framePosition` stayed within a few hundred frames of what had been READ the whole time
 * and twice went negative, so it is blind to exactly this loss, and on a late reader it would invent a gap. This measure never
 * calls late audio a loss: a reader that falls behind but whose ring still holds the audio is within [toleranceFrames] and reports nothing.
 *
 * [sample] returns the frames newly known to be lost (0 when none), only the growth of the worst deficit over a tolerance, never twice
 * for the same loss. Single-threaded: the reader thread owns it. Pure, so every branch is a JVM test.
 *
 * **Drift is measured apart from jitter (r3, Kotlin M1).** The HAL's clock and ours differ by tens of ppm, so the deficit from one baseline grows
 * for the whole call. Carrying it into a re-anchored baseline (r2) let drift fill the ring tolerance after 17 to 32 minutes, after which any
 * reader hiccup of 60 ms or more read as a gap. Instead the baseline never moves, and the deficit is measured above its own FLOOR: the smallest
 * deficit of the last [FLOOR_NS]. Drift and a steady offset live in the floor (it follows them within milliseconds, never more than a few ms of
 * lag at 100 ppm); a hiccup or a loss is a step ABOVE it, so a hiccup keeps the whole tolerance whatever the call's age, and a real loss counts in
 * full. A loss stays above the floor for [FLOOR_NS] and is reported once; when the floor catches up to the new level the watermark follows it
 * down, so the next loss is judged on its own.
 */
internal class TakeoverLossDetect(
    private val sampleRate: Int,
    /** The ring's capacity in frames: a deficit up to this is audio still waiting in it. */
    ringFrames: Int,
) {
    private val toleranceFrames: Long = maxOf(ringFrames.toLong(), MIN_TOLERANCE_FRAMES)
    private val minReportFrames: Long = sampleRate.toLong() * MIN_REPORT_MS / 1000L
    private var baselined = false
    private var nanosBase = 0L
    private var readBase = 0L
    private var reported = 0L

    /** The smallest deficit seen in each one-second bucket of the last [FLOOR_NS]: (bucket, minimum), oldest first. */
    private val minima = ArrayDeque<LongArray>()

    fun sample(framesRead: Long, nanos: Long): Long {
        if (!baselined) {
            baselined = true; nanosBase = nanos; readBase = framesRead
            noteDeficit(nanos, 0L)
            return 0L
        }
        val expected = (nanos - nanosBase) * sampleRate / 1_000_000_000L
        val deficit = expected - (framesRead - readBase)
        val above = deficit - noteDeficit(nanos, deficit)
        val lost = above - toleranceFrames
        // The floor caught up with a past loss, or the reader recovered: the watermark follows down, so only a NEW loss is reported later.
        if (lost < reported) reported = lost.coerceAtLeast(0L)
        if (lost - reported >= minReportFrames) {
            val newly = lost - reported
            reported = lost
            return newly
        }
        return 0L
    }

    /** Records [deficit] in its bucket, drops buckets older than [FLOOR_NS], and returns the floor: the smallest deficit still held. */
    private fun noteDeficit(nanos: Long, deficit: Long): Long {
        val bucket = nanos / BUCKET_NS
        val last = minima.lastOrNull()
        if (last != null && last[0] == bucket) { if (deficit < last[1]) last[1] = deficit } else minima.addLast(longArrayOf(bucket, deficit))
        val oldest = bucket - FLOOR_NS / BUCKET_NS
        while (minima.first()[0] < oldest) minima.removeFirst()
        return minima.minOf { it[1] }
    }

    companion object {
        /** The smallest ring tolerance (the same 100 ms as [DirectAudioRecorderSession]'s). */
        const val MIN_TOLERANCE_FRAMES = 4_800L

        /** How far back the floor looks: long enough to hold the reader's normal state between hiccups, short enough to follow drift within milliseconds. */
        const val FLOOR_NS = 30_000_000_000L
        private const val BUCKET_NS = 1_000_000_000L

        /** A loss smaller than this is not worth a gap mark (design: 60 ms). */
        const val MIN_REPORT_MS = 60L
    }
}
