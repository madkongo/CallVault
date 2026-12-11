/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G12-A2 (design W3-G12 §3.2, §9 GapExpectationTest): the verdict table of the gap sweep's judgement. Times are in ms; the history
 * starts at 1 000 s, turns the master switch off at 5 000 s and on again at 9 000 s.
 */
class GapExpectationTest {

    private val allOn = ExpectState(master = true, carrier = true, autoIn = true, autoOut = true)
    private val masterOff = allOn.copy(master = false)
    private val outOff = allOn.copy(autoOut = false)

    private fun s(seconds: Long) = seconds * 1_000L

    private fun expectation(
        steps: List<BackStep> = emptyList(),
        unshut: List<UnshutSpan> = emptyList(),
        boundaries: List<ExpectBoundary> = listOf(
            ExpectBoundary.at(allOn, s(1_000)), ExpectBoundary.at(masterOff, s(5_000)), ExpectBoundary.at(allOn, s(9_000)),
        ),
    ) = GapExpectation(sinceMs = s(1_000), boundaries = boundaries, steps = steps, unshut = unshut)

    private fun notJudged(why: NotJudgedWhy) = GapVerdict.NotJudged(why)

    @Test
    fun `a call before the history began is not judged and says so`() {
        assertEquals(notJudged(NotJudgedWhy.BEFORE_HISTORY), expectation().judge(s(500), incoming = true))
    }

    @Test
    fun `a call under the settings of its time is judged by them, whatever the settings are now (cases a and b)`() {
        val e = expectation()
        // (a) taken while recording was off, switched on again before Home opened: not a gap.
        assertEquals(GapVerdict.NotExpected, e.judge(s(6_000), incoming = true))
        // (b) a real miss while recording was on, followed by switching it off: still a gap.
        assertEquals(GapVerdict.Expected, e.judge(s(3_000), incoming = true))
        assertEquals(GapVerdict.Expected, e.judge(s(10_000), incoming = false))
    }

    @Test
    fun `a change at plus or minus sixty seconds that disagrees makes the call ambiguous`() {
        val e = expectation()
        assertEquals(notJudged(NotJudgedWhy.AMBIGUOUS), e.judge(s(5_000) + 60_000, incoming = true))
        assertEquals(notJudged(NotJudgedWhy.AMBIGUOUS), e.judge(s(5_000) - 60_000, incoming = true))
        assertEquals(GapVerdict.NotExpected, e.judge(s(5_000) + 120_000, incoming = true))
        assertEquals(GapVerdict.Expected, e.judge(s(5_000) - 120_000, incoming = true))
    }

    @Test
    fun `a change that gives the same answer for the call's direction leaves the call judged`() {
        val e = expectation(boundaries = listOf(ExpectBoundary.at(allOn, s(1_000)), ExpectBoundary.at(outOff, s(5_000))))
        // Outgoing was switched off at 5 000 s; an INCOMING call 10 s later is expected under both sides.
        assertEquals(GapVerdict.Expected, e.judge(s(5_000) + 10_000, incoming = true))
        assertEquals(notJudged(NotJudgedWhy.AMBIGUOUS), e.judge(s(5_000) + 10_000, incoming = false))
    }

    @Test
    fun `a backward step of ten minutes makes only calls within the step and ninety seconds of a disagreeing change ambiguous`() {
        val step = BackStep(loMs = s(4_900), hiMs = s(5_700), stepMs = 600_000, fromCallLog = false)
        val e = expectation(steps = listOf(step))
        // 650 s after the change, in the doubly covered range, within 600 s + 90 s: ambiguous.
        assertEquals(notJudged(NotJudgedWhy.AMBIGUOUS), e.judge(s(5_000) + 650_000, incoming = true))
        // A boundary 3 h from the call in the same interval: judged.
        val far = expectation(
            steps = listOf(BackStep(loMs = s(15_000), hiMs = s(15_800), stepMs = 600_000, fromCallLog = false)),
            boundaries = listOf(ExpectBoundary.at(allOn, s(1_000)), ExpectBoundary.at(masterOff, s(5_000)), ExpectBoundary.at(allOn, s(5_100))),
        )
        assertEquals(GapVerdict.Expected, far.judge(s(15_400), incoming = true))
        // The same call with no step: 650 s from the change is far outside the tolerance, so judged.
        assertEquals(GapVerdict.NotExpected, expectation().judge(s(5_000) + 650_000, incoming = true))
    }

    @Test
    fun `a forward jump of any size changes nothing`() {
        // No step is measured for a forward jump (ClockStepsTest); with no step, stamps order the pair.
        assertEquals(GapVerdict.NotExpected, expectation().judge(s(7_000), incoming = true))
        assertEquals(GapVerdict.Expected, expectation().judge(s(30_000), incoming = true))
    }

    @Test
    fun `a late boundary is a range and a call anywhere in it is ambiguous`() {
        val late = ExpectBoundary(masterOff, wallMs = s(5_000), fromWallMs = s(4_000), late = true)
        val e = expectation(boundaries = listOf(ExpectBoundary.at(allOn, s(1_000)), late))
        assertEquals(notJudged(NotJudgedWhy.AMBIGUOUS), e.judge(s(4_500), incoming = true))
        assertEquals(GapVerdict.Expected, e.judge(s(3_000), incoming = true))
        assertEquals(GapVerdict.NotExpected, e.judge(s(5_000) + 120_000, incoming = true))
    }

    @Test
    fun `an unreadable entry covers only the span between its neighbours, and only when they disagree`() {
        val unreadable = ExpectBoundary(null, -1L, -1L, late = false)
        val disagree = expectation(boundaries = listOf(ExpectBoundary.at(allOn, s(1_000)), unreadable, ExpectBoundary.at(masterOff, s(5_000))))
        assertEquals(notJudged(NotJudgedWhy.AMBIGUOUS), disagree.judge(s(3_000), incoming = true))
        // Outside the span the calls are judged normally.
        assertEquals(GapVerdict.NotExpected, disagree.judge(s(6_000), incoming = true))
        val agree = expectation(boundaries = listOf(ExpectBoundary.at(allOn, s(1_000)), unreadable, ExpectBoundary.at(allOn, s(5_000))))
        assertEquals(GapVerdict.Expected, agree.judge(s(3_000), incoming = true))
    }

    @Test
    fun `a boot that ended with no shutdown reading holds only a call near a disagreeing change`() {
        val span = UnshutSpan(bootCount = 7, lastReadingWallMs = s(4_900), loMs = s(4_900), hiMs = s(5_300))
        val e = expectation(unshut = listOf(span))
        assertEquals(notJudged(NotJudgedWhy.BOOT_NO_SHUTDOWN_READING), e.judge(s(5_000) + 200_000, incoming = true))
        // No disagreeing boundary near the span: judged, even though the span exists.
        val quiet = expectation(unshut = listOf(span), boundaries = listOf(ExpectBoundary.at(allOn, s(1_000))))
        assertEquals(GapVerdict.Expected, quiet.judge(s(5_000), incoming = true))
    }

    @Test
    fun `a step found in the call log is named as such`() {
        val step = BackStep(loMs = s(4_900), hiMs = s(5_700), stepMs = 600_000, fromCallLog = true)
        assertEquals(notJudged(NotJudgedWhy.CALL_LOG_WENT_BACK), expectation(steps = listOf(step)).judge(s(5_000) + 650_000, incoming = true))
    }

    @Test
    fun `one past change never makes later calls ambiguous for good`() {
        // A master-off afternoon at 5 000 s: a call a day later is judged by its own state.
        assertEquals(GapVerdict.Expected, expectation().judge(s(9_000) + 86_400_000L, incoming = true))
    }
}
