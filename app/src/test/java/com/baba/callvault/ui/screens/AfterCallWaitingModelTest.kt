/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The waiting list never commits a Delete before its Undo window ends or the list closes, and survives a rotation (round 2, H2). */
class AfterCallWaitingModelTest {

    @Test
    fun `a Delete tap only marks the row and is not due before ten seconds`() {
        val m = WaitingListModel().delete("a.ogg", nowMs = 1_000)
        assertEquals(setOf("a.ogg"), m.pending.keys)
        assertTrue("nothing to commit at 9.9 s", m.due(nowMs = 10_900).isEmpty())
        assertEquals(listOf("a.ogg"), m.due(nowMs = 11_000))
        assertEquals(100L, m.nextDueInMs(nowMs = 10_900))
        assertNull(WaitingListModel().nextDueInMs(0))
    }

    @Test
    fun `Undo and Undo all drop the marks, so nothing is committed`() {
        val m = WaitingListModel().delete("a.ogg", 0).deleteAll(listOf("b.ogg", "c.ogg"), 5)
        assertEquals(setOf("a.ogg", "b.ogg", "c.ogg"), m.pending.keys)
        assertEquals(setOf("b.ogg", "c.ogg"), m.undo("a.ogg").pending.keys)
        assertTrue(m.undoAll().pending.keys == setOf("a.ogg"))
        assertTrue(m.undo("a.ogg").undoAll().pending.isEmpty())
    }

    @Test
    fun `the list closes only when nothing is undecided AND no Undo is pending, never at zero calls with a mark`() {
        assertFalse("not loaded yet", WaitingListModel.shouldClose(loaded = false, undecidedRows = 0, pendingMarks = 0))
        assertFalse("the last row was just deleted: its Undo is showing", WaitingListModel.shouldClose(true, 0, 1))
        assertFalse(WaitingListModel.shouldClose(true, 2, 0))
        assertTrue(WaitingListModel.shouldClose(true, 0, 0))
    }

    @Test
    fun `marks of calls that left the store by themselves are dropped`() {
        val m = WaitingListModel().delete("a.ogg", 0).delete("b.ogg", 0)
        assertEquals(setOf("b.ogg"), m.onlyIn(setOf("b.ogg", "z.ogg")).pending.keys)
    }

    @Test
    fun `the marks and the Undo-all batch survive a rotation`() {
        val m = WaitingListModel().delete("a.ogg", 123).deleteAll(listOf("b|odd.ogg", "c.ogg"), 456)
        assertEquals(m, WaitingListModel.decode(m.encode()))
        assertEquals(WaitingListModel(), WaitingListModel.decode(listOf("junk", "p|x|a", "p|1|", "q|1|a")))
    }

    @Test
    fun `a list that opened by itself ignores taps for 600 ms`() {
        assertFalse(WaitingListModel.acceptsTap(openedAtMs = 1_000, nowMs = 1_599))
        assertTrue(WaitingListModel.acceptsTap(openedAtMs = 1_000, nowMs = 1_600))
    }
}
