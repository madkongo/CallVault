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
 * BabApps #545 S1-H3 (round 2): the live call's list dump runs on the 15 s backstop ONLY when a cheap watch (the binder's set of enabled accessibility uids
 * plus a link to the audio server's death) agreed with a dump at the start of the call; a change of that set or the server's death reads the list at once.
 * Unavailable, throwing or disagreeing watch = the old 3 s dump for the whole call, said in one line. Each test drives the real hold and keeper with a
 * counting fake of the list, one simulated second per tick.
 */
class A11yPeriodicCostTest {
    private class Fake(var list: MutableList<Int>) : A11yUidAccess {
        val dumps = AtomicInteger(); val writes = AtomicInteger()
        override fun readDump(): String? { dumps.incrementAndGet(); return if (list.isEmpty()) "No UIDs present." else "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n") }
        override fun write(uids: List<Int>): Int { writes.incrementAndGet(); list = uids.toMutableList(); return 0 }
    }
    private class Queue { val jobs = ArrayList<Runnable>(); fun post(d: Long, r: Runnable) { jobs += r }; fun drain() { var n = 0; while (jobs.isNotEmpty() && n++ < 50) jobs.removeAt(0).run() } }
    private class Watch(var set: Set<Int>? = setOf(10320), var throws: Boolean = false, var linkable: Boolean = true) {
        var reads = 0; var callback: (() -> Unit)? = null; var unlinked = false
        fun read(): Set<Int>? { reads++; if (throws) throw IllegalStateException("no binder"); return set }
        fun link(cb: () -> Unit): AutoCloseable? = if (!linkable) null else { callback = cb; AutoCloseable { unlinked = true } }
    }

    private var now = 0L
    private fun started(f: Fake, q: Queue, w: Watch): A11yHold =
        A11yHold(f, { now }, 0L, q::post, ownUid = 2000, a11ySet = w::read, deathWatch = w::link).also { it.begin(); q.drain() }

    private fun tick(h: A11yHold, q: Queue) { now += 1_000; h.watchTick(); h.periodicCheck(); q.drain() }
    private fun said(h: A11yHold, word: String) = h.diagnostics().contains(word)

    @Test fun `a watch that agrees with the dump slows a quiet 60 second call to at most 4 dumps instead of 20`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q, Watch())
        assertTrue(h.diagnostics(), said(h, "WATCH_SLOW"))
        val before = f.dumps.get()
        repeat(60) { tick(h, q) }
        assertTrue("dumps=${f.dumps.get() - before}", f.dumps.get() - before <= 4)
    }

    @Test fun `four guard polls in one second make one watch read`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val w = Watch(); val h = started(f, q, w)
        val before = w.reads
        repeat(8) { now += 250; h.watchTick() } // 2 s of 250 ms polls
        assertEquals("one read per second, 2 s", 2, w.reads - before)
        now += 250 * 3; h.watchTick(); now += 250; val mid = w.reads; h.watchTick()
        assertEquals("the next poll inside the second reads nothing", mid, w.reads)
    }

    @Test fun `a service set change with no configuration change repairs a dropped uid in the same tick`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val w = Watch(); val h = started(f, q, w)
        repeat(5) { tick(h, q) }
        w.set = setOf(10321); f.list = mutableListOf(10321) // an accessibility service was replaced: AudioService re-pushes its own list, without our uid
        tick(h, q)
        assertTrue(f.list.toString(), 2000 in f.list)
        assertTrue(h.diagnostics(), said(h, "REASSERT (A11Y_SET_CHANGED)"))
        repeat(40) { tick(h, q) } // the dump later agrees with the new set: still the slow mode
        assertFalse(h.diagnostics(), said(h, "WATCH_FAST"))
    }

    @Test fun `the audio server dying puts the list back once it is up and the 3 s dump takes over`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val w = Watch(); val h = started(f, q, w)
        repeat(3) { tick(h, q) }
        f.list = mutableListOf(10320); w.callback!!.invoke(); q.drain()
        assertTrue(f.list.toString(), 2000 in f.list)
        assertTrue(h.diagnostics(), said(h, "WATCH_FAST_SERVER_DIED"))
        val before = f.dumps.get(); repeat(30) { tick(h, q) }
        assertTrue("3 s dump again: ${f.dumps.get() - before}", f.dumps.get() - before >= 9)
        assertTrue(w.unlinked)
    }

    @Test fun `an unreadable, throwing or unlinkable watch keeps the 3 s dump and says why once`() {
        for (w in listOf(Watch(set = null), Watch(throws = true), Watch(linkable = false))) {
            val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q, w)
            assertTrue(h.diagnostics(), said(h, "WATCH_FAST_UNAVAILABLE"))
            val before = f.dumps.get(); repeat(60) { tick(h, q) }
            assertTrue("old rate: ${f.dumps.get() - before}", f.dumps.get() - before >= 19)
            assertEquals(1, Regex("WATCH_").findAll(h.diagnostics()).count())
            f.list = mutableListOf(10320); tick(h, q); tick(h, q); tick(h, q); tick(h, q)
            assertTrue("3 s repair kept: ${f.list}", 2000 in f.list)
        }
    }

    @Test fun `a watch that disagrees with the dump at the start keeps the 3 s dump`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q, Watch(set = setOf(999)))
        assertTrue(h.diagnostics(), said(h, "WATCH_FAST_DISAGREE"))
    }

    @Test fun `a dump that later disagrees with the watch drops to the 3 s dump for the rest of the call`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q, Watch())
        repeat(5) { tick(h, q) }
        f.list = mutableListOf(10320, 555, 2000) // a writer the binder does not know
        repeat(16) { tick(h, q) }
        assertTrue(h.diagnostics(), said(h, "WATCH_FAST_DISAGREE"))
        val before = f.dumps.get(); repeat(30) { tick(h, q) }
        assertTrue(f.dumps.get() - before >= 9)
    }

    @Test fun `a set that becomes unreadable mid-call drops to the 3 s dump`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val w = Watch(); val h = started(f, q, w)
        w.set = null; tick(h, q)
        assertTrue(h.diagnostics(), said(h, "WATCH_FAST_UNAVAILABLE"))
    }

    @Test fun `a drop with no signal at all is still found within the backstop`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q, Watch())
        tick(h, q); f.list = mutableListOf(10320)
        var ticks = 0
        while (2000 !in f.list && ticks < 40) { tick(h, q); ticks++ }
        assertTrue("after $ticks s", ticks <= A11yHold.BACKSTOP_MS / 1_000)
    }

    @Test fun `a storm of configuration changes never reads faster than the old rate`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q, Watch())
        val before = f.dumps.get()
        repeat(60) { now += 1_000; h.noteConfigChange(); h.watchTick(); h.periodicCheck(); q.drain() }
        assertTrue("reads=${f.dumps.get() - before}", f.dumps.get() - before <= 21)
    }

    @Test fun `a check, a configuration change and the periodic turn in one tick make one read`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q, Watch())
        now += A11yHold.BACKSTOP_MS
        val before = f.dumps.get()
        h.noteConfigChange(); h.requestCheck(A11yWord.CALL_APP_CHANGED); h.periodicCheck(); q.drain()
        assertEquals(1, f.dumps.get() - before)
    }

    @Test fun `the guard reading a changed capture brings a list read within the old 3 s bound`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val h = started(f, q, Watch())
        var caps = listOf(VoipCallCandidates.RawCap(10417, 7, false, true))
        val kit = NearGuardKit(h, { caps }, { 10417 }, { null }, {}, { true }, {}, mayHold = { true })
        kit.tickOnWorker(0L) { null }; q.drain()
        val quiet = f.dumps.get()
        now += 1_000; kit.tickOnWorker(NearGuard.PERIOD_MS) { null }; q.drain()
        assertEquals(quiet, f.dumps.get())
        f.list = mutableListOf(10320)
        caps = caps + VoipCallCandidates.RawCap(10555, 1, false, true) // another app starts recording: a recording-configuration change
        now += 3_000; kit.tickOnWorker(2 * NearGuard.PERIOD_MS) { null }; q.drain()
        assertTrue(2000 in f.list)
        assertTrue(h.diagnostics(), said(h, "REASSERT (CONFIG_CHANGED)"))
    }

    @Test fun `the call's end unlinks the audio server watch`() {
        val f = Fake(mutableListOf(10320)); val q = Queue(); val w = Watch(); val h = started(f, q, w)
        h.end()
        assertTrue(w.unlinked)
    }
}
