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

    fun sample(framesRead: Long, nanos: Long): Long {
        if (!baselined) {
            baselined = true; nanosBase = nanos; readBase = framesRead
            return 0L
        }
        val expected = (nanos - nanosBase) * sampleRate / 1_000_000_000L
        val deficit = expected - (framesRead - readBase)
        val lost = deficit - toleranceFrames
        if (lost - reported >= minReportFrames) {
            val newly = lost - reported
            reported = lost
            return newly
        }
        // Drift (r2 M2): the HAL's clock and ours differ by tens of ppm, so a deficit measured from ONE baseline grows for the whole call and, after
        // half an hour or so, would cross the threshold with nothing lost. A loss is a STEP, so the measure is re-anchored every [REANCHOR_NS] while
        // nothing is pending: what is kept is the part of the deficit the ring can explain (never more than the tolerance), so a real loss after
        // the anchor still counts in full, and what is dropped is only drift (about 10 frames per 2 s at 100 ppm) and an already reported loss.
        if (nanos - nanosBase >= REANCHOR_NS) {
            val keep = deficit.coerceIn(0L, toleranceFrames)
            nanosBase = nanos; readBase = framesRead + keep; reported = 0L
        }
        return 0L
    }

    companion object {
        /** The smallest ring tolerance (the same 100 ms as [DirectAudioRecorderSession]'s). */
        const val MIN_TOLERANCE_FRAMES = 4_800L

        /** How often the measure is re-anchored: short enough that drift never adds up, long enough that a stall is far above it. */
        const val REANCHOR_NS = 2_000_000_000L

        /** A loss smaller than this is not worth a gap mark (design: 60 ms). */
        const val MIN_REPORT_MS = 60L
    }
}
