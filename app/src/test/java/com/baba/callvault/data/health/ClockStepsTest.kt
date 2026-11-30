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

/** G12-A2 (design W3-G12 §3.2, §9 ResidualDetectorsTest and the clock rows of GapExpectationTest): measured steps and the two residual detectors. */
class ClockStepsTest {

    private fun r(wall: Long, elapsed: Long, boot: Int, kind: ReadingKind = ReadingKind.SWEEP) = ClockReading(wall, elapsed, boot, kind)
    private fun min(m: Long) = m * 60_000L

    @Test
    fun `a clock that only moves forward adds no step, whatever the jump`() {
        val ev = ClockSteps.fromReadings(listOf(r(1_000_000, 1_000, 1), r(1_000_000 + min(300), 1_000 + min(1), 1)))
        assertTrue(ev.steps.isEmpty())
    }

    @Test
    fun `a same-boot step back of ten minutes is measured with its doubly covered range`() {
        // Two readings 60 s apart on the elapsed clock whose wall clock moved back by ten minutes net.
        val ev = ClockSteps.fromReadings(listOf(r(10_000_000, 100_000, 3), r(10_000_000 + 60_000 - min(10), 160_000, 3)))
        val step = ev.steps.single()
        assertEquals(min(10), step.stepMs)
        assertEquals(10_000_000 - min(10), step.loMs)
        assertEquals(10_000_000L + 60_000L, step.hiMs)
    }

    @Test
    fun `a one millisecond wobble between two readings over six hours is no step`() {
        val six = min(360)
        val ev = ClockSteps.fromReadings(listOf(r(10_000_000, 100_000, 3), r(10_000_000 + six - 1, 100_000 + six, 3)))
        assertTrue(ev.steps.isEmpty())
    }

    @Test
    fun `a slew of three seconds back over six hours is no step`() {
        val six = min(360)
        val ev = ClockSteps.fromReadings(listOf(r(10_000_000, 100_000, 3), r(10_000_000 + six - 3_000, 100_000 + six, 3)))
        assertTrue(ev.steps.isEmpty())
    }

    @Test
    fun `a net of the floor itself is a step`() {
        val ev = ClockSteps.fromReadings(listOf(r(10_000_000, 100_000, 3), r(10_000_000 + 60_000 - ClockSteps.SAME_BOOT_NOISE_MS, 160_000, 3)))
        assertEquals(ClockSteps.SAME_BOOT_NOISE_MS, ev.steps.single().stepMs)
    }

    @Test
    fun `a reboot with the wall clock forward adds nothing`() {
        val ev = ClockSteps.fromReadings(listOf(r(10_000_000, 100_000, 3, ReadingKind.SHUTDOWN), r(10_500_000, 5_000, 4, ReadingKind.START)))
        assertTrue(ev.steps.isEmpty())
        assertTrue(ev.unshut.isEmpty())
    }

    @Test
    fun `a reboot with the clock two hours back leaves a range bounded by the readings`() {
        val ev = ClockSteps.fromReadings(listOf(r(100_000_000, 100_000, 3, ReadingKind.SHUTDOWN), r(100_000_000 - min(120), 5_000, 4, ReadingKind.START)))
        val step = ev.steps.single()
        assertEquals(min(120), step.stepMs)
        assertEquals(100_000_000 - min(120) - 5_000, step.loMs)
        assertEquals(100_000_000L, step.hiMs)
    }

    @Test
    fun `a boot whose last reading is not a shutdown reading is reported and bounded`() {
        val ev = ClockSteps.fromReadings(listOf(r(10_000_000, 100_000, 3, ReadingKind.SWEEP), r(10_900_000, 5_000, 4, ReadingKind.START)))
        val span = ev.unshut.single()
        assertEquals(3, span.bootCount)
        assertEquals(10_000_000L, span.loMs)
        assertEquals(10_900_000L + GapExpectation.TOLERANCE_MS, span.hiMs)
    }

    @Test
    fun `a clean shutdown reading leaves nothing to report`() {
        val ev = ClockSteps.fromReadings(listOf(r(10_000_000, 100_000, 3, ReadingKind.SHUTDOWN), r(10_900_000, 5_000, 4, ReadingKind.START)))
        assertTrue(ev.unshut.isEmpty())
    }

    @Test
    fun `a call log whose end times go back is a measured step with both calls named`() {
        val entries = listOf(
            CallLogEntry(startedAt = 10_000_000, durationSeconds = 60, isIncoming = true, label = null, rowId = 1),
            // Written after row 1 but stamped an hour earlier.
            CallLogEntry(startedAt = 10_000_000 - min(60), durationSeconds = 30, isIncoming = false, label = null, rowId = 2),
        )
        val step = ClockSteps.fromCallLog(entries).single()
        assertEquals(10_000_000L, step.olderCallAt)
        assertEquals(10_000_000L - min(60), step.newerCallAt)
        assertTrue(step.step.fromCallLog)
        assertEquals(min(60) + 60_000L - 30_000L, step.step.stepMs)
    }

    @Test
    fun `a call log in order, or out of order by a few seconds, is no step`() {
        val inOrder = listOf(
            CallLogEntry(10_000_000, 60, true, null, rowId = 1), CallLogEntry(11_000_000, 60, true, null, rowId = 2),
        )
        assertTrue(ClockSteps.fromCallLog(inOrder).isEmpty())
        val noise = listOf(CallLogEntry(10_000_000, 60, true, null, rowId = 1), CallLogEntry(10_000_000 + 58_000, 2, true, null, rowId = 2))
        assertTrue(ClockSteps.fromCallLog(noise).isEmpty())
    }
}
