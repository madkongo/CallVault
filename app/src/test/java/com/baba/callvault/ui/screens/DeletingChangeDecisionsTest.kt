/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import com.baba.callvault.ui.screens.PendingDeletingChange.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What each deleting row writes, asks and shows (G09-B r1 repair): the decisions the Compose rows only run. */
class DeletingChangeDecisionsTest {

    private val D = DeletingChangeDecisions
    private fun snap(local: Int = 0, drive: Int = 0, cap: Long = 0L, ask: Boolean = false, del: Boolean = false) =
        DeletingChangeRules.Snapshot(local, drive, cap, ask, del)
    private fun asked(o: DeletingOutcome) = (o as DeletingOutcome.Ask).change
    private fun applied(o: DeletingOutcome) = (o as DeletingOutcome.Apply).writes

    // ---- shorten (local, drive) ----
    @Test fun `shortening local asks and writes nothing yet`() {
        assertEquals(Kind.LOCAL, asked(D.localPeriodPick(linkedStored = false, local = 90, days = 30)).kind)
    }
    @Test fun `lengthening local applies at once`() {
        assertEquals(listOf(RetentionWrite.LocalDays(90)), applied(D.localPeriodPick(false, 30, 90)))
    }
    @Test fun `a local pick in a stored link also writes link off, before the days`() {
        assertEquals(listOf(RetentionWrite.Linked(false), RetentionWrite.LocalDays(90)), applied(D.localPeriodPick(true, 30, 90)))
    }
    @Test fun `a drive pick in a stored link also writes link off, before the days`() {
        assertEquals(listOf(RetentionWrite.Linked(false), RetentionWrite.DriveDays(90)), applied(D.drivePeriodPick(true, 30, 90)))
    }
    @Test fun `shortening drive asks`() {
        assertEquals(Kind.DRIVE, asked(D.drivePeriodPick(false, 90, 30)).kind)
    }

    // ---- lower cap ----
    @Test fun `a lower cap asks and a higher cap applies`() {
        assertEquals(Kind.CAP, asked(D.capPick(from = 10L shl 30, bytes = 5L shl 30)).kind)
        assertEquals(listOf(RetentionWrite.CapBytes(20L shl 30)), applied(D.capPick(10L shl 30, 20L shl 30)))
        assertEquals(Kind.CAP, asked(D.capPick(from = 0L, bytes = 5L shl 30)).kind)
    }

    // ---- link ----
    @Test fun `linking that shortens drive asks, linking that does not applies with the drive copy`() {
        assertEquals(Kind.LINK, asked(D.linkSwitch(true, local = 30, drive = 90)).kind)
        assertEquals(listOf(RetentionWrite.Linked(true), RetentionWrite.DriveDays(90)), applied(D.linkSwitch(true, 90, 30)))
    }
    @Test fun `unlinking deletes nothing and applies at once`() {
        assertEquals(listOf(RetentionWrite.Linked(false)), applied(D.linkSwitch(false, 30, 90)))
    }

    // ---- linked period ----
    @Test fun `a shorter linked period asks, a longer one writes both sides`() {
        assertEquals(Kind.LINKED_PERIOD, asked(D.linkedPeriodPick(90, 90, 30)).kind)
        assertEquals(listOf(RetentionWrite.LocalDays(180), RetentionWrite.DriveDays(180)), applied(D.linkedPeriodPick(90, 90, 180)))
    }

    // ---- Keep to Ask / unanswered to delete ----
    @Test fun `Ask turned on while unanswered deletes is asked before the permission step`() {
        assertNotNull(D.askModePick(modeIsKeep = true, unansweredDeletes = true))
        assertNull(D.askModePick(modeIsKeep = true, unansweredDeletes = false))
        assertNull(D.askModePick(modeIsKeep = false, unansweredDeletes = true))
    }
    @Test fun `unanswered to delete while the mode is Ask is asked, while Keep or a Keep pick it is not`() {
        assertNotNull(D.unansweredPick(pickedDelete = true, modeIsAsk = true, wasDelete = false))
        assertNull(D.unansweredPick(pickedDelete = true, modeIsAsk = false, wasDelete = false))
        assertNull(D.unansweredPick(pickedDelete = false, modeIsAsk = true, wasDelete = true))
        assertNull(D.unansweredPick(pickedDelete = true, modeIsAsk = true, wasDelete = true))
    }

    // ---- Confirm writes, per Kind ----
    @Test fun `confirm LOCAL writes the days, and link off first when stored`() {
        val c = PendingDeletingChange(Kind.LOCAL, 90, 0, 30)
        assertEquals(listOf(RetentionWrite.LocalDays(30)), D.confirmWrites(c, snap(local = 90), linkedStored = false))
        assertEquals(listOf(RetentionWrite.Linked(false), RetentionWrite.LocalDays(30)), D.confirmWrites(c, snap(local = 90), true))
    }
    @Test fun `confirm DRIVE writes the drive days, and link off first when stored`() {
        val c = PendingDeletingChange(Kind.DRIVE, 90, 0, 30)
        assertEquals(listOf(RetentionWrite.DriveDays(30)), D.confirmWrites(c, snap(drive = 90), false))
        assertEquals(listOf(RetentionWrite.Linked(false), RetentionWrite.DriveDays(30)), D.confirmWrites(c, snap(drive = 90), true))
    }
    @Test fun `confirm LINKED_PERIOD writes three values`() {
        val c = PendingDeletingChange(Kind.LINKED_PERIOD, 90, 90, 30)
        assertEquals(
            listOf(RetentionWrite.Linked(true), RetentionWrite.LocalDays(30), RetentionWrite.DriveDays(30)),
            D.confirmWrites(c, snap(local = 90, drive = 90), true),
        )
    }
    @Test fun `confirm LINK writes the Drive days from the device period`() {
        val c = PendingDeletingChange(Kind.LINK, 30, 90, 30)
        assertEquals(listOf(RetentionWrite.Linked(true), RetentionWrite.DriveDays(30)), D.confirmWrites(c, snap(local = 30, drive = 90), false))
    }
    @Test fun `confirm CAP writes the cap`() {
        val c = PendingDeletingChange(Kind.CAP, 0, 0, 5L shl 30)
        assertEquals(listOf(RetentionWrite.CapBytes(5L shl 30)), D.confirmWrites(c, snap(cap = 0), false))
    }
    @Test fun `confirm ASK_PAIR writes no storage value`() {
        val c = PendingDeletingChange(Kind.ASK_PAIR, 0, 0, 0)
        assertTrue(D.confirmWrites(c, snap(ask = false, del = true), false).isEmpty())
    }

    // ---- the isCurrent gate at Confirm ----
    @Test fun `confirm writes nothing when the value changed under the dialog`() {
        assertTrue(D.confirmWrites(PendingDeletingChange(Kind.LOCAL, 90, 0, 30), snap(local = 60), false).isEmpty())
        assertTrue(D.confirmWrites(PendingDeletingChange(Kind.DRIVE, 90, 0, 30), snap(drive = 60), false).isEmpty())
        assertTrue(D.confirmWrites(PendingDeletingChange(Kind.LINK, 30, 90, 30), snap(local = 30, drive = 60), false).isEmpty())
        assertTrue(D.confirmWrites(PendingDeletingChange(Kind.CAP, 0, 0, 5L shl 30), snap(cap = 1L shl 30), false).isEmpty())
    }
    @Test fun `the Ask or Delete confirm proceeds only while the pair still deletes`() {
        val askOn = D.askModePick(true, true)!!
        assertTrue(D.mayProceed(askOn, snap(ask = false, del = true)))
        assertFalse(D.mayProceed(askOn, snap(ask = false, del = false)))
        assertFalse(D.mayProceed(askOn, snap(ask = true, del = true)))
        val delOn = D.unansweredPick(true, modeIsAsk = true, wasDelete = false)!!
        assertTrue(D.mayProceed(delOn, snap(ask = true, del = false)))
        assertFalse(D.mayProceed(delOn, snap(ask = true, del = true)))
    }

    // ---- the linked/mismatch display ----
    @Test fun `a stored link with two different periods is shown unlinked, equal periods shown linked`() {
        assertTrue(D.isLinkedShown(true, 30, 30))
        assertFalse(D.isLinkedShown(true, 30, 90))
        assertFalse(D.isLinkedShown(false, 30, 30))
    }
}
