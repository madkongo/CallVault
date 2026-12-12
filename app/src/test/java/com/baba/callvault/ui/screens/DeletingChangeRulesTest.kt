/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.os.Parcel
import com.baba.callvault.ui.screens.PendingDeletingChange.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-B (design 3.2, N2-024 rows): every change that deletes MORE is asked first, and a change that deletes less is not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeletingChangeRulesTest {

    private val R = DeletingChangeRules

    @Test fun `period off to N is asked as turning on`() {
        val c = R.localPeriod(from = 0, to = 30)!!
        assertEquals(Kind.LOCAL, c.kind)
        assertTrue(c.isTurningOn)
    }

    @Test fun `period N to a shorter M is asked as shortening`() {
        val c = R.drivePeriod(from = 90, to = 30)!!
        assertEquals(Kind.DRIVE, c.kind)
        assertFalse(c.isTurningOn)
    }

    @Test fun `period longer, same or off is applied without asking`() {
        assertNull(R.localPeriod(from = 30, to = 90))
        assertNull(R.localPeriod(from = 30, to = 30))
        assertNull(R.localPeriod(from = 30, to = 0))
        assertNull(R.localPeriod(from = 0, to = 0))
    }

    @Test fun `a stored non-preset period counts, so 45 to 30 is asked and 45 to 60 is not`() {
        assertNotNull(R.localPeriod(from = 45, to = 30))
        assertNull(R.localPeriod(from = 45, to = 60))
    }

    @Test fun `linked period asks when either side gets stricter`() {
        assertNotNull(R.linkedPeriod(local = 90, drive = 0, to = 30))   // drive off to 30
        assertNotNull(R.linkedPeriod(local = 0, drive = 90, to = 30))   // local off to 30
        assertNotNull(R.linkedPeriod(local = 30, drive = 90, to = 60))  // drive 90 to 60
        assertNull(R.linkedPeriod(local = 30, drive = 30, to = 90))
        assertNull(R.linkedPeriod(local = 30, drive = 90, to = 0))
    }

    @Test fun `linking asks only when it shortens Drive`() {
        assertEquals(Kind.LINK, R.link(local = 30, drive = 0)!!.kind)
        assertEquals(Kind.LINK, R.link(local = 30, drive = 90)!!.kind)
        assertNull(R.link(local = 90, drive = 30))
        assertNull(R.link(local = 0, drive = 30))
    }

    @Test fun `space limit off to N and a lower limit are asked, a higher one is not`() {
        assertTrue(R.cap(from = 0L, to = 1L shl 30)!!.isTurningOn)
        assertFalse(R.cap(from = 4L shl 30, to = 1L shl 30)!!.isTurningOn)
        assertNull(R.cap(from = 1L shl 30, to = 4L shl 30))
        assertNull(R.cap(from = 1L shl 30, to = 0L))
    }

    @Test fun `a non-preset stored limit counts as itself`() {
        assertNotNull(R.cap(from = 3_000_000_000L, to = 1L shl 30))
    }

    @Test fun `Ask turned on while delete-if-unanswered is stored is asked first`() {
        assertEquals(Kind.ASK_PAIR, R.askOn(modeIsKeep = true, unansweredDeletes = true)!!.kind)
        assertNull(R.askOn(modeIsKeep = true, unansweredDeletes = false))
        assertNull(R.askOn(modeIsKeep = false, unansweredDeletes = true))
    }

    @Test fun `delete-if-unanswered while mode is Ask is asked, while mode is Keep it is not`() {
        assertEquals(Kind.ASK_PAIR, R.unansweredDelete(modeIsAsk = true, wasDelete = false)!!.kind)
        assertNull(R.unansweredDelete(modeIsAsk = false, wasDelete = false))
        assertNull(R.unansweredDelete(modeIsAsk = true, wasDelete = true))
    }

    @Test fun `a change is current only while what it was asked from is still stored`() {
        val snap = DeletingChangeRules.Snapshot(local = 90, drive = 90, cap = 0L, modeIsAsk = false, unansweredDeletes = true)
        assertTrue(R.isCurrent(R.localPeriod(from = 90, to = 30)!!, snap))
        assertFalse(R.isCurrent(R.localPeriod(from = 60, to = 30)!!, snap))
        assertTrue(R.isCurrent(R.askOn(modeIsKeep = true, unansweredDeletes = true)!!, snap))
        assertFalse(R.isCurrent(R.askOn(modeIsKeep = true, unansweredDeletes = true)!!, snap.copy(modeIsAsk = true)))
        assertFalse(R.isCurrent(R.askOn(modeIsKeep = true, unansweredDeletes = true)!!, snap.copy(unansweredDeletes = false)))
        assertFalse(R.isCurrent(R.cap(from = 4L shl 30, to = 1L shl 30)!!, snap))
        assertFalse(R.isCurrent(R.linkedPeriod(local = 30, drive = 90, to = 7)!!, snap))
        assertFalse(R.isCurrent(R.link(local = 30, drive = 0)!!, snap))
    }

    @Test fun `every kind has its own words and none is empty`() {
        val all = listOf(
            R.localPeriod(0, 30), R.localPeriod(90, 30), R.cap(0L, 1L), R.cap(9L, 1L), R.link(30, 0),
            R.linkedPeriod(0, 0, 7), R.askOn(true, true), R.unansweredDelete(true, false),
        ).map { it!! }
        all.forEach { assertTrue(it.titleRes != 0 && it.messageRes != 0 && it.confirmRes != 0) }
    }

    @Test fun `a pending change survives the saved-state round trip`() {
        val c = R.linkedPeriod(local = 30, drive = 90, to = 7)!!
        val p = Parcel.obtain()
        p.writeParcelable(c, 0)
        p.setDataPosition(0)
        val back = p.readParcelable<PendingDeletingChange>(PendingDeletingChange::class.java.classLoader)
        p.recycle()
        assertEquals(c, back)
    }

    @Test
    fun `a shorter period while ask and delete are on is asked, a longer one or another mode is not`() {
        assertEquals(PendingDeletingChange.Kind.ASK_DELAY, DeletingChangeRules.shorterDelay(true, true, 24, 6)!!.kind)
        assertEquals(null, DeletingChangeRules.shorterDelay(true, true, 6, 24))
        assertEquals(null, DeletingChangeRules.shorterDelay(true, false, 24, 6))
        assertEquals(null, DeletingChangeRules.shorterDelay(false, true, 24, 6))
    }

    @Test
    fun `the shorter-period question stands only while the period it was asked from is still stored`() {
        val change = DeletingChangeRules.shorterDelay(true, true, 24, 6)!!
        assertTrue(DeletingChangeRules.isCurrent(change, DeletingChangeRules.Snapshot(0, 0, 0L, true, true, unansweredHours = 24)))
        assertFalse(DeletingChangeRules.isCurrent(change, DeletingChangeRules.Snapshot(0, 0, 0L, true, true, unansweredHours = 72)))
        assertFalse(DeletingChangeRules.isCurrent(change, DeletingChangeRules.Snapshot(0, 0, 0L, true, false, unansweredHours = 24)))
    }
}
