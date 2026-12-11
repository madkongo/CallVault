/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G12-A2 (design W3-G12 §3.2): the detector's verdict form, the watermark rule and the counts. The old boolean form is covered by CallGapDetectorTest. */
class CallGapDetectorVerdictTest {

    private fun s(seconds: Long) = seconds * 1_000L
    private fun call(at: Long, incoming: Boolean = true) = CallLogEntry(s(at), 60, incoming, null)

    private fun sweep(entries: List<CallLogEntry>, watermark: Long = 0L, judge: (CallLogEntry) -> GapVerdict) =
        CallGapDetector.sweep(entries, listOf(s(1)), judge, watermark, ringCapacity = 20, windowStart = s(10))

    @Test
    fun `each verdict lands in its own list and the counts add up`() {
        val result = sweep(listOf(call(100), call(200), call(300), call(400))) {
            when (it.startedAt) {
                s(100) -> GapVerdict.Expected
                s(200) -> GapVerdict.NotExpected
                s(300) -> GapVerdict.NotJudged(NotJudgedWhy.AMBIGUOUS)
                else -> GapVerdict.Pending(ReadFailure.HISTORY)
            }
        }
        assertEquals(listOf(s(100)), result.gaps.map { it.startedAt })
        assertEquals(1, result.notExpectedCount)
        assertEquals(listOf(NotJudgedWhy.AMBIGUOUS), result.notJudged.map { it.why })
        assertEquals(listOf(s(400)), result.pending.map { it.startedAt })
        assertEquals(4, result.unobservedRead)
    }

    @Test
    fun `the watermark never passes a pending call, and a final not-judged call may be passed`() {
        val judge: (CallLogEntry) -> GapVerdict = { if (it.startedAt == s(200)) GapVerdict.Pending(ReadFailure.HISTORY) else GapVerdict.NotJudged(NotJudgedWhy.BEFORE_HISTORY) }
        val result = sweep(listOf(call(100), call(200), call(300)), judge = judge)
        assertEquals(s(200) - 1, result.newWatermark)
        val passed = sweep(listOf(call(100), call(300)), judge = judge)
        assertEquals(s(300), passed.newWatermark)
    }

    @Test
    fun `a pending call below the old watermark cannot lower it`() {
        val result = sweep(listOf(call(200)), watermark = s(150)) { GapVerdict.Pending(ReadFailure.HISTORY) }
        assertEquals(s(200) - 1, result.newWatermark)
        assertTrue(result.newWatermark >= s(150))
    }

    @Test
    fun `an observed call is never judged`() {
        var judged = 0
        val result = CallGapDetector.sweep(listOf(call(100)), listOf(s(160)), { judged++; GapVerdict.Expected }, 0L, 20, s(10))
        assertEquals(0, judged)
        assertEquals(0, result.unobservedRead)
    }
}
