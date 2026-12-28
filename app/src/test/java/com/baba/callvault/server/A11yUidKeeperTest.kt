/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.SafeLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522: the keeper reads before it writes, writes "current plus ours" or "current minus ours", and trusts only the read-back. */
class A11yUidKeeperTest {

    /** A fake audio policy: prints its list in the real dump format and records every write. */
    private class FakePolicy(var list: MutableList<Int>, var dumpOk: Boolean = true) : A11yUidAccess {
        val writes = ArrayList<List<Int>>()
        var status = 0
        var throwOnWrite: Throwable? = null
        var store = true
        var afterWrite: () -> Unit = {}
        var reads = 0
        override fun readDump(): String? {
            reads++
            if (!dumpOk) return null
            if (list.isEmpty()) return "\tAccessibility UIDs: No UIDs present.\n\tInput Method Service UID=-1"
            return "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n") + "\n\tInput Method Service UID=10255"
        }
        override fun write(uids: List<Int>): Int {
            throwOnWrite?.let { throw it }
            writes += uids
            if (status == 0 && store) list = uids.toMutableList()
            afterWrite()
            return status
        }
    }

    private var now = 1_000L
    private val lines = ArrayList<SafeLine>()
    private fun keeper(p: FakePolicy) = A11yUidKeeper(p, { now }, sink = { lines += it })

    @Test fun laterForeignChangeIsNeverCorrected() {
        val p = FakePolicy(mutableListOf(7))
        p.afterWrite = { p.list = mutableListOf(9, 2000) }
        val k = keeper(p)
        assertEquals(A11yUidKeeper.Outcome.On(true), k.assertList(A11yWord.SET, A11yWord.CALL_START))
        assertEquals(listOf(listOf(7, 2000)), p.writes)
        assertEquals(listOf(9, 2000), p.list)
    }

    @Test fun unknownReadbackAndFailedRemovalKeepCleanupProof() {
        val p = FakePolicy(mutableListOf(7))
        val marker = object : A11yMarker {
            var marked = false
            override fun isSet() = marked
            override fun set(): Boolean { marked = true; return true }
            override fun clear() { marked = false }
        }
        val k = A11yUidKeeper(p, { now }, marker = marker)
        p.afterWrite = { p.dumpOk = false }
        assertEquals(A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_UNREADABLE), k.assertList(A11yWord.SET, A11yWord.CALL_START))
        assertFalse(k.isConfirmedWithin(2000))
        assertTrue(marker.marked)
        p.dumpOk = true
        p.status = 1
        assertEquals(A11yWord.FAILED_SETTER_STATUS, k.closeAndRemove(A11yWord.REMOVE, A11yWord.CALL_END))
        assertTrue(marker.marked)
    }

    @Test fun `ours is added to the list as read, keeping the other uid`() {
        val p = FakePolicy(mutableListOf(10320))
        val o = keeper(p).assertList(A11yWord.SET, A11yWord.CALL_START)
        assertEquals(A11yUidKeeper.Outcome.On(true), o)
        assertEquals(listOf(listOf(10320, 2000)), p.writes)
    }

    @Test fun `an empty list gets ours alone, never anything else`() {
        val p = FakePolicy(mutableListOf())
        assertTrue(keeper(p).assertList(A11yWord.SET, A11yWord.CALL_START).isOn)
        assertEquals(listOf(listOf(2000)), p.writes)
    }

    @Test fun `ours already there is confirmed by the read with no write`() {
        val p = FakePolicy(mutableListOf(10320, 2000))
        assertEquals(A11yUidKeeper.Outcome.On(false), keeper(p).assertList(A11yWord.REASSERT, A11yWord.NEAR_SILENCED))
        assertTrue(p.writes.isEmpty())
    }

    @Test fun `an unreadable list is never written and says why`() {
        val p = FakePolicy(mutableListOf(10320), dumpOk = false)
        assertEquals(A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_UNREADABLE), keeper(p).assertList(A11yWord.SET, A11yWord.CALL_START))
        assertTrue("a write from an unreadable list could drop another app's uid", p.writes.isEmpty())
        assertEquals(2, p.reads) // one retry
    }

    @Test fun `a setter that throws is a failure with its own word`() {
        val p = FakePolicy(mutableListOf()).apply { throwOnWrite = NoSuchMethodException("x") }
        assertEquals(A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_SETTER_THREW), keeper(p).assertList(A11yWord.SET, A11yWord.CALL_START))
    }

    @Test fun `a non-zero status is a failure even when the list then reads ours`() {
        val p = FakePolicy(mutableListOf()).apply { status = -22 }
        assertEquals(A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_SETTER_STATUS), keeper(p).assertList(A11yWord.SET, A11yWord.CALL_START))
    }

    @Test fun `a write the read-back does not show is not stored, and ON is not claimed`() {
        val p = FakePolicy(mutableListOf(10320)).apply { store = false }
        val k = keeper(p)
        assertEquals(A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_NOT_STORED), k.assertList(A11yWord.SET, A11yWord.CALL_START))
        assertFalse(k.isConfirmedWithin(2_000))
    }

    @Test fun `the confirmation answers a re-take for two seconds, then the list is read again`() {
        val p = FakePolicy(mutableListOf())
        val k = keeper(p)
        k.assertList(A11yWord.SET, A11yWord.CALL_START)
        val readsAfterSet = p.reads
        now += 1_900
        assertTrue(k.confirmOn(A11yWord.BEFORE_RETAKE))
        assertEquals("a young confirmation costs no read", readsAfterSet, p.reads)
        now += 200
        assertTrue(k.confirmOn(A11yWord.BEFORE_RETAKE))
        assertEquals("an old one is read again", readsAfterSet + 1, p.reads)
    }

    @Test fun `an old confirmation with a list that lost ours writes it back`() {
        val p = FakePolicy(mutableListOf())
        val k = keeper(p)
        k.assertList(A11yWord.SET, A11yWord.CALL_START)
        p.list = mutableListOf(10187) // an accessibility change rewrote the list
        now += 5_000
        assertTrue(k.confirmOn(A11yWord.BEFORE_RETAKE))
        assertEquals(listOf(10187, 2000), p.list)
    }

    @Test fun `a re-take is not confirmed when the list cannot be read`() {
        val p = FakePolicy(mutableListOf(2000), dumpOk = false)
        assertFalse(keeper(p).confirmOn(A11yWord.BEFORE_RETAKE))
    }

    @Test fun `removing takes only ours and keeps the others`() {
        val p = FakePolicy(mutableListOf(10320, 2000, 77))
        assertEquals(A11yWord.REMOVED, keeper(p).remove(A11yWord.REMOVE, A11yWord.CALL_END))
        assertEquals(listOf(10320, 77), p.list)
    }

    @Test fun `removing writes the list as it is now, so a change the user made during the call is kept`() {
        val p = FakePolicy(mutableListOf(10320, 2000))
        val k = keeper(p)
        k.assertList(A11yWord.SET, A11yWord.CALL_START)
        p.list = mutableListOf(555, 2000) // the user changed accessibility during the call
        k.remove(A11yWord.REMOVE, A11yWord.CALL_END)
        assertEquals(listOf(555), p.list)
    }

    @Test fun `nothing to remove writes nothing`() {
        val p = FakePolicy(mutableListOf(10320))
        assertEquals(A11yWord.NOT_PRESENT, keeper(p).remove(A11yWord.CLEAN_STALE, A11yWord.DAEMON_START))
        assertTrue(p.writes.isEmpty())
    }

    @Test fun `an unreadable list at the end is left alone`() {
        val p = FakePolicy(mutableListOf(2000), dumpOk = false)
        assertEquals(A11yWord.FAILED_UNREADABLE, keeper(p).remove(A11yWord.REMOVE, A11yWord.CALL_END))
        assertTrue(p.writes.isEmpty())
    }

    @Test fun `a removal the read-back does not show is NOT_REMOVED`() {
        val p = FakePolicy(mutableListOf(2000)).apply { store = false }
        assertEquals(A11yWord.NOT_REMOVED, keeper(p).remove(A11yWord.REMOVE, A11yWord.CALL_END))
    }

    @Test fun `every action leaves one always-on line with the list before, after and the result`() {
        val p = FakePolicy(mutableListOf(10320))
        keeper(p).assertList(A11yWord.SET, A11yWord.CALL_START)
        assertEquals("VoIP a11y SET (CALL_START): before=[u10320] wrote=true after=[u10320,u2000] result=ON", lines.single().render())
    }

    @Test fun `removing the confirmation on remove means a later re-take reads again`() {
        val p = FakePolicy(mutableListOf())
        val k = keeper(p)
        k.assertList(A11yWord.SET, A11yWord.CALL_START)
        k.remove(A11yWord.REMOVE, A11yWord.CALL_END)
        assertFalse(k.isConfirmedWithin(2_000))
    }
}
