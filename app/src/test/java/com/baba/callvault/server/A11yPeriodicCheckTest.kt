/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522 rc3 finding 1: Android dropped our uid mid-call with no Settings change; the worker finds out by reading, and a changed call-app capture asks first. */
class A11yPeriodicCheckTest {
    private class Fake(var list: MutableList<Int>) : A11yUidAccess {
        val dumps = AtomicInteger(); val writes = AtomicInteger()
        override fun readDump(): String? { dumps.incrementAndGet(); return if (list.isEmpty()) "No UIDs present." else "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n") }
        override fun write(uids: List<Int>): Int { writes.incrementAndGet(); list = uids.toMutableList(); return 0 }
    }
    private class Queue { val jobs = ArrayList<Runnable>(); fun post(d: Long, r: Runnable) { jobs += r }; fun drain() { var n = 0; while (jobs.isNotEmpty() && n++ < 50) jobs.removeAt(0).run() } }

    private var now = 0L
    private fun started(f: Fake, q: Queue): A11yHold = A11yHold(f, { now }, 0L, q::post, ownUid = 2000).also { it.begin(); q.drain() }

    @Test fun `a list that loses our uid with no observer event is repaired within one period`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        assertEquals(listOf(10320, 2000), f.list)
        f.list = mutableListOf(10320) // Android rewrote the list; nothing told the app
        now += A11yHold.PERIODIC_MS
        h.periodicCheck(); q.drain()
        assertTrue(f.list.toString(), 2000 in f.list)
        assertTrue(h.diagnostics(), h.diagnostics().contains("REASSERT (PERIODIC_CHECK)"))
        assertTrue(h.diagnostics(), h.diagnostics().contains("UID_MISSING"))
    }

    @Test fun `the repair clears the confirmation at once so no blind re-take happens`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        assertTrue(h.confirmedWithin(2_000))
        f.list = mutableListOf(10320); now += A11yHold.PERIODIC_MS
        h.periodicCheck()
        q.jobs.removeAt(0).run() // the worker's read finds it missing; the repair is queued, not yet run
        assertFalse(h.confirmedWithin(2_000))
        assertEquals(1, q.jobs.size)
        q.drain()
        assertTrue(2000 in f.list)
    }

    @Test fun `an unchanged list is read, not written and not logged`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        val logged = h.diagnostics(); val writes = f.writes.get()
        repeat(5) { now += A11yHold.PERIODIC_MS; h.periodicCheck(); q.drain() }
        assertEquals(writes, f.writes.get())
        assertEquals(logged, h.diagnostics())
    }

    @Test fun `a check inside the period reads nothing`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        now += A11yHold.PERIODIC_MS; h.periodicCheck(); q.drain()
        val dumps = f.dumps.get()
        now += A11yHold.PERIODIC_MS - 1; h.periodicCheck(); q.drain()
        assertEquals(dumps, f.dumps.get())
    }

    @Test fun `one list job at a time, and none after the call ends`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        now += A11yHold.PERIODIC_MS; h.periodicCheck(); h.periodicCheck()
        assertEquals(1, q.jobs.size)
        q.drain(); h.end()
        val dumps = f.dumps.get()
        now += A11yHold.PERIODIC_MS; h.periodicCheck(); q.drain()
        assertEquals(dumps, f.dumps.get())
    }

    @Test fun `a call-app capture change asks for a check and blocks a re-take until it answers`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        f.list = mutableListOf(10320)
        h.requestCheck(A11yWord.CALL_APP_CHANGED)
        assertFalse("a re-take must not trust the old confirmation", h.confirmOn(A11yWord.BEFORE_RETAKE))
        q.drain()
        assertTrue(2000 in f.list)
        assertTrue(h.diagnostics(), h.diagnostics().contains("REASSERT (CALL_APP_CHANGED)"))
        assertTrue(h.confirmOn(A11yWord.BEFORE_RETAKE))
    }

    @Test fun `the guard reading that sees the call app appear or change asks the hold, before any act`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        var caps = listOf(VoipCallCandidates.RawCap(10417, 7, false, true))
        val kit = NearGuardKit(h, { caps }, { 10417 }, { null }, {}, { true }, {}, mayHold = { true })
        f.list = mutableListOf(10320)
        kit.tickOnWorker(0L) { null } // APPEARED
        assertFalse(h.confirmedWithin(2_000))
        q.drain()
        assertTrue(2000 in f.list)
        assertTrue(h.diagnostics(), h.diagnostics().contains("REASSERT (CALL_APP_CHANGED)"))
        f.list = mutableListOf(10320)
        caps = listOf(VoipCallCandidates.RawCap(10417, 1, false, true)) // the source changed
        kit.tickOnWorker(NearGuard.PERIOD_MS) { null }
        q.drain()
        assertTrue(2000 in f.list)
    }

    @Test fun `repairs never stop after the log cap, only the log lines do`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        repeat(A11yHold.MAX_PERIODIC_REPAIRS + 5) {
            f.list = mutableListOf(10320); now += A11yHold.PERIODIC_MS
            h.periodicCheck(); q.drain()
            assertTrue("repair ${it + 1}: ${f.list}", 2000 in f.list)
        }
        assertEquals(A11yHold.MAX_PERIODIC_REPAIRS, Regex("UID_MISSING").findAll(h.diagnostics()).count())
        assertTrue(h.diagnostics().contains("PERIODIC_CAPPED"))
    }
}
