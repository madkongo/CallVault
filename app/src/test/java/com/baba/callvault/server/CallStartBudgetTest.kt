/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G06 §2.2 / §8: the call start's cancel cannot be reset by a later START, and reads no call state (NH2a). */
class CallStartBudgetTest {

    @Test
    fun `a STOP after the start ends it even when a later START is accepted`() {
        val serials = CallStartSerials()
        val first = serials.onAcceptedStart(nowMs = 0)
        serials.onStop()
        serials.onAcceptedStart(nowMs = 10) // the old stopRequested flag was reset here
        assertTrue(first.ended())
        assertEquals("a STOP arrived", first.endReason())
    }

    @Test
    fun `a stale serial ends it`() {
        val serials = CallStartSerials()
        val first = serials.onAcceptedStart(0)
        val second = serials.onAcceptedStart(1)
        assertTrue(first.ended())
        assertFalse(second.ended())
        assertFalse(serials.isCurrent(first.serial))
        assertTrue(serials.isCurrent(second.serial))
    }

    @Test
    fun `the user's STOPPED ends it`() {
        var stopped = false
        val budget = CallStartSerials { stopped }.onAcceptedStart(0)
        assertFalse(budget.ended())
        stopped = true
        assertEquals("recording was switched off", budget.endReason())
    }

    @Test
    fun `an unreadable STOPPED never cancels`() {
        val budget = CallStartSerials { error("prefs unreadable") }.onAcceptedStart(0)
        assertNull(budget.endReason())
    }

    @Test
    fun `the end reason and its code come from one read, so a setting that flips between two reads cannot split them`() {
        var reads = 0
        val budget = CallStartSerials { reads++ == 0 }.onAcceptedStart(0) // true on the first read only
        val end = budget.endSnapshot()
        assertEquals(CallStartBudget.EndReasonCode.SWITCHED_OFF, end?.code)
        assertEquals("recording was switched off", end?.reason)
        assertEquals("one read of the setting, not two", 1, reads)
    }

    @Test
    fun `renewed keeps the serial and the STOP baseline`() {
        val serials = CallStartSerials()
        val budget = serials.onAcceptedStart(0)
        val renewed = budget.renewed(5_000)
        assertEquals(budget.serial, renewed.serial)
        assertEquals(5_000L, renewed.startedAtMs)
        serials.onStop()
        assertTrue("a STOP before the renewal still ends it", renewed.ended())
    }

    @Test
    fun `a STOP that came before this start does not end it`() {
        val serials = CallStartSerials()
        serials.onStop()
        assertFalse(serials.onAcceptedStart(0).ended())
    }

    @Test
    fun `R2-L1 - a start ended by the next call's STANDBY is told apart from a STOP or a newer START`() {
        val serials = CallStartSerials()
        val waiting = serials.onAcceptedStart(0)
        serials.onNewCallAnnounced()
        assertTrue(waiting.endedByNewCall())
        val other = CallStartSerials()
        val stoppedAfter = other.onAcceptedStart(0)
        other.onNewCallAnnounced()
        other.onStop()
        assertTrue("R3-L1: a STOP after the STANDBY keeps the notice due", stoppedAfter.endedByNewCall())
        val plain = CallStartSerials()
        val stopped = plain.onAcceptedStart(0)
        plain.onStop()
        assertFalse("a plain STOP is the ordinary end", stopped.endedByNewCall())
        val replaced = CallStartSerials()
        val old = replaced.onAcceptedStart(0)
        replaced.onAcceptedStart(1)
        assertFalse(old.endedByNewCall())
    }
}
