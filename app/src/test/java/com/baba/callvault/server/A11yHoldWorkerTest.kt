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

/** BabApps #522 review round: the feeder never does list I/O, the start never waits long, the guard's flags are atomic. */
class A11yHoldWorkerTest {
    private class Fake(var list: MutableList<Int>, var dumpOk: Boolean = true) : A11yUidAccess {
        val dumps = AtomicInteger(); val writes = AtomicInteger()
        override fun readDump(): String? { dumps.incrementAndGet(); return if (!dumpOk) null else if (list.isEmpty()) "No UIDs present." else
            "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n") }
        override fun write(uids: List<Int>): Int { writes.incrementAndGet(); list = uids.toMutableList(); return 0 }
    }

    /** A worker that runs nothing until the test drains it. */
    private class Queue { val jobs = ArrayList<Runnable>(); fun post(delayMs: Long, r: Runnable) { jobs += r }; fun drain() { while (jobs.isNotEmpty()) jobs.removeAt(0).run() } }

    private var now = 0L

    @Test fun `the feeder's confirm question never reads or writes the list, the worker does`() {
        val f = Fake(mutableListOf(10320)); val q = Queue()
        val h = A11yHold(f, { now }, 0L, q::post)
        q.drain(); // begin is not called: the confirmed state is empty
        val dumpsBefore = f.dumps.get()
        h.confirmOn(A11yWord.NEAR_SILENCED); h.confirmOn(A11yWord.BEFORE_RETAKE); h.confirmOn(A11yWord.ZERO_RUN)
        assertEquals("the feeder touched the list", dumpsBefore, f.dumps.get())
        assertEquals(0, f.writes.get())
        q.drain()
        assertTrue("the worker did the read", f.dumps.get() > dumpsBefore)
    }

    @Test fun `zero-run evidence asks the worker at most once in two seconds`() {
        val f = Fake(mutableListOf(10320)); val q = Queue()
        val h = A11yHold(f, { now }, 0L, q::post)
        repeat(50) { now += 20; h.confirmOn(A11yWord.ZERO_RUN) }
        assertEquals(1, q.jobs.size)
        q.drain() // one job at a time: the next question waits for the pending one
        now += 2_000; h.confirmOn(A11yWord.ZERO_RUN)
        assertEquals(1, q.jobs.size)
    }

    @Test fun `the start waits for the worker only a bounded time and falls back to no-list, then upgrades`() {
        val f = Fake(mutableListOf(10320)); val q = Queue()
        val h = A11yHold(f, { now }, 20L, q::post)
        h.begin() // the worker never runs in time
        assertEquals(MicPath(A11yWord.NO_LIST, A11yWord.LIST_PENDING), h.path)
        q.drain()
        assertEquals(MicPath(A11yWord.A11Y, A11yWord.LIST_CONFIRMED), h.path)
    }

    @Test fun `the start reads once and never retries an unreadable list`() {
        val f = Fake(mutableListOf(10320), dumpOk = false); val h = A11yHold(f, { now })
        h.begin()
        assertEquals(1, f.dumps.get())
        assertEquals(0, f.writes.get())
    }

    @Test fun `no re-take while the guard is acting`() {
        val h = A11yHold(Fake(mutableListOf()), { now })
        assertFalse(h.retakesStopped)
        h.guardActing(true); assertTrue(h.retakesStopped)
        h.guardActing(false); assertFalse(h.retakesStopped)
    }

    @Test fun `soon keeps the earliest reading time under concurrent callers`() {
        val g = NearGuard(CallAppGuard(), { emptyList() }, { 1 }, { false }, object : NearGuard.Actions {
            override fun releaseNear() {}; override fun reassert() = true; override fun reopen() = true; override fun giveUp(uid: Int) {}
        }, log = {})
        val ts = (1..8).map { i -> Thread { g.soon(1_000L + i * 10) } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertTrue(g.due(1_000L + 10 + NearGuard.SOON_MS))
        assertFalse(g.due(1_000L + 10 + NearGuard.SOON_MS - 1))
    }
}
