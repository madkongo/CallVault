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

/**
 * BabApps #545 S1-H3: the live call's list read ran `dumpsys media.audio_policy` every 3 s. It now runs every [A11yHold.PERIODIC_MS], plus at once (at
 * most every [A11yHold.CHANGE_MIN_GAP_MS], the old rate) when the guard's own binder reading of the captures changes (a recording-configuration change).
 * Each test drives the real hold and keeper with a counting fake of the list, one simulated second per tick.
 */
class A11yPeriodicCostTest {
    private class Fake(var list: MutableList<Int>) : A11yUidAccess {
        val dumps = AtomicInteger(); val writes = AtomicInteger()
        override fun readDump(): String? { dumps.incrementAndGet(); return if (list.isEmpty()) "No UIDs present." else "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n") }
        override fun write(uids: List<Int>): Int { writes.incrementAndGet(); list = uids.toMutableList(); return 0 }
    }
    private class Queue { val jobs = ArrayList<Runnable>(); fun post(d: Long, r: Runnable) { jobs += r }; fun drain() { var n = 0; while (jobs.isNotEmpty() && n++ < 50) jobs.removeAt(0).run() } }

    private var now = 0L
    private fun started(f: Fake, q: Queue): A11yHold = A11yHold(f, { now }, 0L, q::post, ownUid = 2000).also { it.begin(); q.drain() }

    /** The OLD behaviour, as a reference: a read every 3 s. */
    private val oldPeriodMs = 3_000L

    @Test fun `a quiet 60 second call reads the list at most 4 times instead of 20`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        val before = f.dumps.get()
        repeat(60) { now += 1_000; h.periodicCheck(); q.drain() }
        val reads = f.dumps.get() - before
        assertTrue("reads=$reads", reads <= 4)
        assertEquals(60_000L / oldPeriodMs, 20L) // the reference rate this replaces
    }

    @Test fun `a drop that comes with a configuration change is repaired within the old 3 s bound`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        repeat(5) { now += 1_000; h.periodicCheck(); q.drain() } // quiet: the clock for the last read starts at the first tick
        f.list = mutableListOf(10320) // Android drops our uid ...
        h.noteConfigChange() // ... and the guard's binder reading sees the capture config change
        var ticks = 0
        while (2000 !in f.list && ticks < 10) { now += 1_000; ticks++; h.periodicCheck(); q.drain() }
        assertTrue("repaired after $ticks s", 2000 in f.list)
        assertTrue("old code repaired within 3 s, so must this: $ticks", ticks <= 3)
    }

    @Test fun `a drop with no event at all is still found within one period`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        now += 1_000; h.periodicCheck(); q.drain()
        f.list = mutableListOf(10320)
        var ticks = 0
        while (2000 !in f.list && ticks < 40) { now += 1_000; ticks++; h.periodicCheck(); q.drain() }
        assertTrue("repaired after $ticks s", ticks <= A11yHold.PERIODIC_MS / 1_000)
    }

    @Test fun `a storm of configuration changes never reads faster than the old rate`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        val before = f.dumps.get()
        repeat(60) { now += 1_000; h.noteConfigChange(); h.periodicCheck(); q.drain() }
        val reads = f.dumps.get() - before
        assertTrue("reads=$reads", reads <= 60_000 / A11yHold.CHANGE_MIN_GAP_MS + 1)
        assertTrue("old rate was 20", reads <= 21)
    }

    @Test fun `a check, a configuration change and the periodic turn in one tick make one read`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        now += A11yHold.PERIODIC_MS
        val before = f.dumps.get()
        h.noteConfigChange()
        h.requestCheck(A11yWord.CALL_APP_CHANGED) // the guard's own order: the check first ...
        h.periodicCheck() // ... then the periodic turn of the same tick
        q.drain()
        assertEquals(1, f.dumps.get() - before)
    }

    @Test fun `a change seen while a job runs is read once after it, not twice`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        now += A11yHold.PERIODIC_MS
        h.periodicCheck() // queued, not run
        val before = f.dumps.get()
        h.noteConfigChange()
        now += 1_000
        h.periodicCheck(); q.drain()
        assertEquals(1, f.dumps.get() - before) // the queued job read; the flag waited for the 3 s gap
    }

    @Test fun `the guard reading a changed capture raises the event, an unchanged one does not`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q)
        var caps = listOf(VoipCallCandidates.RawCap(10417, 7, false, true))
        val kit = NearGuardKit(h, { caps }, { 10417 }, { null }, {}, { true }, {}, mayHold = { true })
        kit.tickOnWorker(0L) { null }; q.drain()
        val quiet = f.dumps.get()
        now += 1_000; kit.tickOnWorker(NearGuard.PERIOD_MS) { null }; q.drain() // same captures
        assertEquals(quiet, f.dumps.get())
        f.list = mutableListOf(10320)
        caps = caps + VoipCallCandidates.RawCap(10555, 1, false, true) // another app starts recording: a recording-configuration change
        now += 3_000; kit.tickOnWorker(2 * NearGuard.PERIOD_MS) { null }; q.drain()
        assertFalse(f.dumps.get() == quiet)
        assertTrue(2000 in f.list)
    }
}
