/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

/** What the clock evidence found: the steps back, the boots that ended with no shutdown reading, and the call-log evidence. */
data class ClockEvidence(val steps: List<BackStep>, val unshut: List<UnshutSpan>, val callLogSteps: List<CallLogStep>) {
    val allSteps: List<BackStep> get() = steps + callLogSteps.map { it.step }

    companion object {
        val NONE = ClockEvidence(emptyList(), emptyList(), emptyList())
    }
}

/** A step found in the call log: the two calls (by stamp) whose order and clock disagree. For the report line. */
data class CallLogStep(val step: BackStep, val olderCallAt: Long, val newerCallAt: Long)

/**
 * Measures backward clock steps from paired readings (G12-A2, design W3-G12 §3.2: no constant, no guess) and from the call log.
 * Pure. A clock that only moves forward keeps every pair in its true order, so only a step BACK makes a wall range doubly covered.
 */
object ClockSteps {

    /** A call-log entry out of order by no more than this is noise (the duration is whole seconds), not a step. */
    const val CALL_LOG_NOISE_MS = 5_000L

    /**
     * Two readings in one boot are taken one after the other, so wall minus elapsed jitters by a millisecond or two, and a network
     * time slew adds seconds over hours. A net movement back below this is no step (the judge's 90 s tolerance already covers it).
     */
    const val SAME_BOOT_NOISE_MS = 5_000L

    private const val MS_PER_SECOND = 1_000L

    /** Steps and unshut boots from [readings], oldest first. */
    fun fromReadings(readings: List<ClockReading>): ClockEvidence {
        val steps = mutableListOf<BackStep>()
        val unshut = mutableListOf<UnshutSpan>()
        for ((r1, r2) in readings.zipWithNext()) {
            if (sameBoot(r1, r2)) sameBootStep(r1, r2)?.let { steps += it }
            else {
                rebootStep(r1, r2)?.let { steps += it }
                if (r1.kind != ReadingKind.SHUTDOWN) {
                    unshut += UnshutSpan(r1.bootCount, r1.wallMs, r1.wallMs, r2.wallMs + GapExpectation.TOLERANCE_MS)
                }
            }
        }
        return ClockEvidence(steps, unshut, emptyList())
    }

    /** A boot count of -1 is unknown: two readings are one boot only when the elapsed clock did not go back. */
    private fun sameBoot(r1: ClockReading, r2: ClockReading): Boolean =
        if (r1.bootCount >= 0 && r2.bootCount >= 0) r1.bootCount == r2.bootCount else r2.elapsedMs >= r1.elapsedMs

    private fun sameBootStep(r1: ClockReading, r2: ClockReading): BackStep? {
        val net = (r2.wallMs - r2.elapsedMs) - (r1.wallMs - r1.elapsedMs)
        val d = -net
        if (d < SAME_BOOT_NOISE_MS) return null
        val elapsed = r2.elapsedMs - r1.elapsedMs
        return BackStep(loMs = r2.wallMs - elapsed, hiMs = r1.wallMs + elapsed, stepMs = d, fromCallLog = false, bootCount = r2.bootCount)
    }

    /** Across a reboot only a wall clock that went back relative to the last reading adds a doubly covered range. */
    private fun rebootStep(r1: ClockReading, r2: ClockReading): BackStep? {
        if (r2.wallMs >= r1.wallMs) return null
        return BackStep(loMs = r2.wallMs - r2.elapsedMs, hiMs = r1.wallMs, stepMs = r1.wallMs - r2.wallMs, fromCallLog = false, bootCount = r2.bootCount)
    }

    /** Detector 1: the call log read in `_ID` order whose ESTIMATED END times go back. [entries] are in `_ID` order, oldest first. */
    fun fromCallLog(entries: List<CallLogEntry>): List<CallLogStep> {
        val out = mutableListOf<CallLogStep>()
        var maxEnd = Long.MIN_VALUE
        var maxEndStart = 0L
        for (e in entries) {
            val end = e.startedAt + e.durationSeconds * MS_PER_SECOND
            if (maxEnd != Long.MIN_VALUE && maxEnd - end > CALL_LOG_NOISE_MS) {
                out += CallLogStep(BackStep(loMs = end, hiMs = maxEnd, stepMs = maxEnd - end, fromCallLog = true), maxEndStart, e.startedAt)
            }
            if (end > maxEnd) { maxEnd = end; maxEndStart = e.startedAt }
        }
        return out
    }
}
