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
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522 round 3: the list's epoch, settle generations, ownership after a failed removal, the marker and the recorder's real uid. */
class A11yRound3ListTest {
    private class Fake(var list: MutableList<Int>) : A11yUidAccess {
        val writes = ArrayList<List<Int>>()
        var reads = 0
        var onRead: () -> Unit = {}
        override fun readDump(): String? {
            reads++
            onRead()
            return if (list.isEmpty()) "\tAccessibility UIDs: No UIDs present." else
                "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n")
        }
        override fun write(uids: List<Int>): Int { writes += uids; list = uids.toMutableList(); return 0 }
    }

    private class Marker(var set: Boolean = false, val works: Boolean = true) : A11yMarker {
        override fun isSet() = set
        override fun set(): Boolean { if (works) set = true; return works }
        override fun clear() { set = false }
    }

    private class Queue { val jobs = ArrayList<Runnable>(); fun post(d: Long, r: Runnable) { jobs += r }; fun drain() { while (jobs.isNotEmpty()) jobs.removeAt(0).run() } }

    // ---- 4: a clear that arrives during a read is not undone by that read ----

    @Test fun `an ON read that began before a clear never confirms ON after it`() {
        val f = Fake(mutableListOf(10320))
        val k = A11yUidKeeper(f, { 0L })
        f.onRead = { k.clearConfirmation() } // the app saw an accessibility change while the job was reading
        assertTrue(k.assertList(A11yWord.REASSERT, A11yWord.NEAR_SILENCED).isOn)
        assertFalse("the clear stands", k.isConfirmedWithin(10_000L))
    }

    @Test fun `without a clear the same read confirms ON`() {
        val k = A11yUidKeeper(Fake(mutableListOf(10320)), { 0L })
        assertTrue(k.assertList(A11yWord.REASSERT, A11yWord.NEAR_SILENCED).isOn)
        assertTrue(k.isConfirmedWithin(10_000L))
    }

    // ---- 5: an older settle chain stops ----

    @Test fun `an older settle chain stops at its next step when a newer change came`() {
        val f = Fake(mutableListOf(10320)); val q = Queue()
        val h = A11yHold(f, { 0L }, 0L, q::post)
        h.begin(); q.drain()
        f.writes.clear()
        f.reads = 0
        h.onAppChange(setOf(7001))
        f.list = mutableListOf(8000)
        h.onAppChange(setOf(7002))
        repeat(4) { q.jobs.removeAt(0).run() }
        assertTrue(q.jobs.isEmpty())
        assertEquals(5, f.reads)
        assertEquals(listOf(listOf(8000, 2000)), f.writes)
    }

    @Test fun supersededDuringSettleRead() = supersedeDuringRead(delayed = false)

    @Test fun supersededDuringRecheckRead() = supersedeDuringRead(delayed = true)

    private fun supersedeDuringRead(delayed: Boolean) {
        val f = Fake(mutableListOf(10320, 2000))
        val q = Queue()
        val marker = Marker()
        val h = A11yHold(f, { 0L }, 0L, q::post, marker)
        var repairs = 0
        h.onListWritten = { repairs++ }
        fun step() = q.jobs.removeAt(0).run()
        h.begin(); step()
        h.onAppChange(null)
        step() // first snapshot
        if (delayed) step() // stable, self still present
        val target = f.reads + if (delayed) 1 else 2
        f.onRead = {
            if (f.reads == target) {
                f.list = mutableListOf(8000)
                h.onAppChange(null)
            }
        }
        step()
        assertTrue(f.writes.isEmpty())
        assertFalse(marker.set)
        assertFalse(h.confirmedWithin(2000))
        assertEquals(0, repairs)
        assertTrue(h.diagnostics(), "result=CHANGED" in h.diagnostics())
        f.list = mutableListOf(9000, 8001, 9000)
        repeat(4) { if (q.jobs.isNotEmpty()) step() }
        assertTrue(q.jobs.isEmpty())
        assertEquals(listOf(listOf(9000, 8001, 9000, 2000)), f.writes)
        assertTrue(marker.set)
        assertEquals(1, repairs)
    }

    @Test fun currentPolicyAndReadBudgetAcrossCallAndCleanup() {
        val f = Fake(mutableListOf(9, 7, 9))
        val marker = Marker()
        val h = A11yHold(f, { 0L }, marker = marker)
        h.begin()
        assertEquals(2, f.reads)
        f.list = mutableListOf(8, 6, 8)
        h.confirmOn(A11yWord.NEAR_SILENCED)
        assertEquals(4, f.reads)
        f.list = mutableListOf(7, 2000, 5, 7)
        h.end()
        assertEquals(6, f.reads)
        assertFalse(marker.set)
        f.list = mutableListOf(6, 4, 6, 2000)
        marker.set()
        assertEquals(A11yWord.REMOVED, A11yHold.cleanStale(f, marker, { false }, { 0L }))
        A11yHold.takeStartupNote()
        assertFalse(marker.set)
        assertEquals(8, f.reads)
        assertEquals(listOf(listOf(9, 7, 9, 2000), listOf(8, 6, 8, 2000), listOf(7, 5, 7), listOf(6, 4, 6)), f.writes)
    }

    // ---- 8: our entry left by a failed removal is ours at the next begin ----

    @Test fun `a 2000 on the list with our marker set is ours and is taken off at the end`() {
        val f = Fake(mutableListOf(10320, 2000))
        val h = A11yHold(f, { 0L }, marker = Marker(set = true))
        h.begin(); h.end()
        assertEquals(listOf(10320), f.list)
    }

    @Test fun `a 2000 on the list without our marker is not ours and stays`() {
        val f = Fake(mutableListOf(10320, 2000))
        val h = A11yHold(f, { 0L }, marker = Marker(set = false))
        h.begin(); h.end()
        assertEquals(listOf(10320, 2000), f.list)
    }

    // ---- 9: the marker, the uid ----

    @Test fun `a marker that cannot be written is said`() {
        val f = Fake(mutableListOf(10320))
        val h = A11yHold(f, { 0L }, marker = Marker(works = false))
        h.begin()
        assertTrue(h.diagnostics(), h.diagnostics().contains("MARKER_FAILED"))
    }

    @Test fun `the list entry is the recorder's real uid and it is said once`() {
        val f = Fake(mutableListOf(10320))
        val h = A11yHold(f, { 0L }, ownUid = 2001)
        h.begin()
        assertEquals(listOf(10320, 2001), f.list)
        assertEquals(1, h.diagnostics().lines().count { it.contains("recorder uid 2001") })
        h.end()
        assertEquals(listOf(10320), f.list)
    }

    @Test fun `a root host does not use the list, takes the no-list path and says so`() {
        val f = Fake(mutableListOf(10320))
        val h = A11yHold(f, { 0L }, ownUid = 0)
        h.begin(); h.end()
        assertTrue(f.writes.isEmpty())
        assertEquals(MicPath(A11yWord.NO_LIST, A11yWord.ROOT_HOST), h.path)
        assertTrue(h.diagnostics(), h.diagnostics().contains("root host, list not used"))
        assertFalse(h.confirmOn(A11yWord.NEAR_SILENCED))
    }

    @Test fun `the daemon-start cleanup leaves the list alone on a root host`() {
        val f = Fake(mutableListOf(10320, 2000))
        assertEquals(A11yWord.ROOT_HOST, A11yHold.cleanStale(f, Marker(set = true), { false }, { 0L }, ownUid = 0))
        assertTrue(f.writes.isEmpty())
    }
}
