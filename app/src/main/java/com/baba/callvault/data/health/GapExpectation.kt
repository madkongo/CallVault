/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import kotlin.math.max
import kotlin.math.min

/** Why a call the sweep read could not be judged. Final (counted, shown on Home), unless it is a pending read. */
enum class NotJudgedWhy { AMBIGUOUS, BEFORE_HISTORY, CALL_LOG_WENT_BACK, BOOT_NO_SHUTDOWN_READING }

sealed interface GapVerdict {
    data object Expected : GapVerdict
    data object NotExpected : GapVerdict
    data class NotJudged(val why: NotJudgedWhy) : GapVerdict

    /** A read this verdict needs failed: the call stays pending and the watermark does not pass it. */
    data class Pending(val why: ReadFailure) : GapVerdict
}

/**
 * A wall range that the clock covered twice because it stepped back by [stepMs] (§3.2): a stamp inside it cannot say which side of
 * the step it belongs to. [fromCallLog] marks a step found in the call log itself rather than in the app's readings.
 */
data class BackStep(val loMs: Long, val hiMs: Long, val stepMs: Long, val fromCallLog: Boolean, val bootCount: Int = -1)

/** A boot that ended with no shutdown reading: its calls stamped in [loMs]..[hiMs] could have been ordered wrongly (detector 2). */
data class UnshutSpan(val bootCount: Int, val lastReadingWallMs: Long, val loMs: Long, val hiMs: Long)

/**
 * Judges an UNOBSERVED call by the settings of its time (G12-A2, design W3-G12 §3.2, N2-088). Pure.
 *
 * A call is judged by the newest boundary at or before its stamp, unless a clock step or the ±[TOLERANCE_MS] tolerance could put it on
 * either side of a boundary AND the settings on the two sides of that boundary give different answers for its direction. One past
 * settings change never makes later calls ambiguous for good: a boundary matters only within its own window.
 */
class GapExpectation(
    val sinceMs: Long,
    /** Oldest first; the first is the seed (state at [sinceMs]). Quarantined entries have a null state. */
    private val boundaries: List<ExpectBoundary>,
    private val steps: List<BackStep> = emptyList(),
    private val unshut: List<UnshutSpan> = emptyList(),
) {

    fun judge(callWallMs: Long, incoming: Boolean): GapVerdict {
        if (callWallMs < sinceMs) return GapVerdict.NotJudged(NotJudgedWhy.BEFORE_HISTORY)
        val known = boundaries.withIndex().filter { it.value.state != null }
        // Newest boundary at or before the call (a quarantined one has no stamp of its own: it sits between its neighbours).
        val sIndex = known.lastOrNull { it.value.wallMs <= callWallMs }?.index
        if (sIndex == null) return GapVerdict.NotJudged(NotJudgedWhy.AMBIGUOUS)
        quarantineVerdict(callWallMs, incoming, sIndex)?.let { return it }
        ambiguityVerdict(callWallMs, incoming, sIndex)?.let { return it }
        val s = boundaries[sIndex].state!!
        return if (s.expects(incoming)) GapVerdict.Expected else GapVerdict.NotExpected
    }

    /** The calls after a boundary with unreadable entries up to the next readable one: judged only when both outer sides agree. */
    private fun quarantineVerdict(c: Long, incoming: Boolean, sIndex: Int): GapVerdict? {
        val next = boundaries.drop(sIndex + 1)
        val unreadable = next.takeWhile { it.state == null }
        if (unreadable.isEmpty()) return null
        val after = next.drop(unreadable.size).firstOrNull()
        // The span runs from the boundary before the damage to the one after it; with nothing after it the span has no outer side.
        if (after != null && c >= after.wallMs) return null
        val before = boundaries[sIndex].state!!
        val afterState = after?.state ?: return GapVerdict.NotJudged(NotJudgedWhy.AMBIGUOUS)
        return if (before.expects(incoming) == afterState.expects(incoming)) null else GapVerdict.NotJudged(NotJudgedWhy.AMBIGUOUS)
    }

    private fun ambiguityVerdict(c: Long, incoming: Boolean, sIndex: Int): GapVerdict? {
        for (i in 1 until boundaries.size) {
            val b = boundaries[i]
            val bState = b.state ?: continue
            val prev = boundaries.subList(0, i).lastOrNull { it.state != null }?.state ?: continue
            if (prev.expects(incoming) == bState.expects(incoming)) continue
            val distance = distanceTo(c, b.fromWallMs, b.wallMs)
            steps.firstOrNull { st -> c in st.loMs..st.hiMs && overlaps(b.fromWallMs, b.wallMs, st.loMs, st.hiMs) && distance <= st.stepMs + TOLERANCE_MS }
                ?.let { return GapVerdict.NotJudged(if (it.fromCallLog) NotJudgedWhy.CALL_LOG_WENT_BACK else NotJudgedWhy.AMBIGUOUS) }
            if (distance <= TOLERANCE_MS) return GapVerdict.NotJudged(NotJudgedWhy.AMBIGUOUS)
            unshut.firstOrNull { u -> c in u.loMs..u.hiMs && distanceBetween(b.fromWallMs, b.wallMs, u.loMs, u.hiMs) <= TOLERANCE_MS }
                ?.let { return GapVerdict.NotJudged(NotJudgedWhy.BOOT_NO_SHUTDOWN_READING) }
        }
        return null
    }

    companion object {
        /** Half-width of the window in which a settings write and a call-log stamp are not ordered by their stamps. */
        const val TOLERANCE_MS = 90_000L

        private fun distanceTo(point: Long, lo: Long, hi: Long): Long = when {
            point < lo -> lo - point
            point > hi -> point - hi
            else -> 0L
        }

        private fun overlaps(aLo: Long, aHi: Long, bLo: Long, bHi: Long): Boolean = max(aLo, bLo) <= min(aHi, bHi)

        private fun distanceBetween(aLo: Long, aHi: Long, bLo: Long, bHi: Long): Long =
            if (overlaps(aLo, aHi, bLo, bHi)) 0L else if (aHi < bLo) bLo - aHi else aLo - bHi
    }
}
