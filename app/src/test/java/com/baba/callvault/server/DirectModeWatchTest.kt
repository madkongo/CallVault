/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.CallModeGate.Verdict
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #569 r4, design §1.3 and §1.4: the mode watch under a manual clock (no thread; the test calls step), and a few tests with the
 * real thread, all bounded by latches with timeouts. T20, T23 to T28 of the design.
 */
class DirectModeWatchTest {
    private class Rig(
        val composite: Boolean = false,
        val modeAt: (Long) -> Int? = { CallMode.IN_CALL },
        val managedAt: (Long) -> Boolean? = { true },
        val readMs: (Long) -> Long = { 0L },
        val budget: StuckBudget = StuckBudgetImpl(),
        /** Runs inside the read, after the clock moved: the test acts as the reader thread while the read is in flight. */
        val inRead: (Long) -> Unit = {},
    ) {
        var now = 0L
        val reads = ArrayList<Long>()
        val witnessReads = AtomicInteger()
        val log = CaptureRecoveryLog { "test" }
        lateinit var watch: DirectModeWatch

        init {
            watch = DirectModeWatch(
                readMode = {
                    val started = now
                    reads += started
                    now += readMs(started)
                    inRead(started)
                    ModeReadResult(modeAt(started), null)
                },
                readWitness = { foreign ->
                    witnessReads.incrementAndGet()
                    Witness(managedAt(now), if (foreign) false else null, if (foreign) false else null, "root", probed = foreign)
                },
                clock = { now },
                hasComposite = composite,
                log = log,
                budget = budget,
                manual = true,
            )
        }

        fun stepAt(t: Long) { now = t; watch.step(t) }
    }

    private fun fresh(a: ModeAnswer): ModeAnswer.Fresh = a as ModeAnswer.Fresh

    // ---- T20: the ask rules ----

    @Test
    fun `an ask with no sample is pending, a step reads at once, and the next ask is fresh`() {
        val r = Rig()
        r.now = 1_000
        assertTrue(r.watch.ask(AskKind.DECISION, 1_000, 1_000, 1_000) is ModeAnswer.Pending)
        r.watch.step(1_000)
        val f = fresh(r.watch.ask(AskKind.DECISION, 1_000, 1_000, 1_000))
        assertEquals(Verdict.OPEN, f.verdict)
        assertEquals(1_000L, f.startedAtMs)
    }

    @Test
    fun `asks closer than 250 ms are merged, the next read waits for the spacing`() {
        val r = Rig()
        r.stepAt(1_000)
        r.now = 1_100
        assertTrue(r.watch.ask(AskKind.DECISION, 1_100, 1_100, 1_100) is ModeAnswer.Pending)
        r.stepAt(1_100)
        assertEquals("no read inside the spacing", listOf(1_000L), r.reads)
        r.stepAt(1_250)
        assertEquals(listOf(1_000L, 1_250L), r.reads)
        assertTrue(r.watch.ask(AskKind.DECISION, 1_100, 1_250, 1_100) is ModeAnswer.Fresh)
    }

    @Test
    fun `with demand off and a healthy session that has seen IN_CALL nothing is read`() {
        val r = Rig()
        r.stepAt(0)
        for (t in 1_000..120_000 step 1_000) r.stepAt(t.toLong())
        assertEquals("only the first read", listOf(0L), r.reads)
    }

    @Test
    fun `a composite session reads once a second for the whole call`() {
        val r = Rig(composite = true)
        for (t in 0..30_000 step 1_000) r.stepAt(t.toLong())
        assertEquals(31, r.reads.size)
    }

    @Test
    fun `T3b a session that never reaches IN_CALL reads every 2 s and stops at 120 s`() {
        val r = Rig(modeAt = { CallMode.RINGTONE })
        for (t in 0..600_000 step 500) r.stepAt(t.toLong())
        assertTrue("reads: ${r.reads.size}", r.reads.size in 59..61)
        assertTrue("the last read: ${r.reads.last()}", r.reads.last() <= 120_000L)
        assertEquals("every two seconds", 2_000L, r.reads[1] - r.reads[0])
    }

    @Test
    fun `with demand on the watch reads once a second`() {
        val r = Rig()
        r.stepAt(0)
        r.watch.demand(true)
        for (t in 100..10_000 step 100) r.stepAt(t.toLong())
        assertEquals(11, r.reads.size)
        r.watch.demand(false)
        for (t in 10_100..60_000 step 100) r.stepAt(t.toLong())
        assertEquals("demand off: no more reads", 11, r.reads.size)
    }

    @Test
    fun `the limits of each kind, and the word the asker gets at the limit`() {
        val r = Rig()
        r.now = 0
        assertTrue(r.watch.ask(AskKind.DECISION, 0, 0, 0) is ModeAnswer.Pending)
        r.now = 2_999
        assertTrue(r.watch.ask(AskKind.DECISION, 0, 2_999, 0) is ModeAnswer.Pending)
        r.now = 3_000
        assertEquals("late", (r.watch.ask(AskKind.DECISION, 0, 3_000, 0) as ModeAnswer.Unreadable).why)
        r.now = 4_499
        assertTrue(r.watch.ask(AskKind.PREOPEN, 0, 4_499, 0) is ModeAnswer.Pending)
        assertEquals("late", (r.watch.ask(AskKind.PREOPEN, 0, 4_500, 0) as ModeAnswer.Unreadable).why)
        assertEquals("late", (r.watch.ask(AskKind.RESUME, 0, 3_000, 0) as ModeAnswer.Unreadable).why)
    }

    @Test
    fun `a pre-open asks for the witness, a decision does not`() {
        val r = Rig()
        r.stepAt(0)
        assertNull(fresh(r.watch.ask(AskKind.DECISION, 0, 0, 0)).witness)
        r.now = 1_000
        r.watch.ask(AskKind.PREOPEN, 1_000, 1_000, 1_000)
        r.stepAt(1_000)
        val f = fresh(r.watch.ask(AskKind.PREOPEN, 1_000, 1_000, 1_000))
        assertEquals(true, f.witness!!.managed)
        assertEquals("root", f.witness!!.pkg)
    }

    @Test
    fun `the witness is read for a flicker sample and for nothing else`() {
        val r = Rig(composite = true, modeAt = { if (it in 2_000L..3_999L) CallMode.NORMAL else CallMode.IN_CALL })
        for (t in 0..6_000 step 1_000) r.stepAt(t.toLong())
        assertEquals("the two flicker samples only", 2, r.witnessReads.get())
    }

    // ---- T21 pure: a 2 s read is fresh; a read that completes after the pre-open limit is not ----

    @Test
    fun `a pre-open accepts a 2 s read and refuses one that completes after 4500 ms`() {
        val slow2 = Rig(readMs = { 2_000L })
        slow2.now = 1_000
        slow2.watch.ask(AskKind.PREOPEN, 1_000, 1_000, 1_000)
        slow2.watch.step(1_000)
        slow2.now = 3_000
        assertTrue(slow2.watch.ask(AskKind.PREOPEN, 1_000, 3_000, 1_000) is ModeAnswer.Fresh)

        val slow5 = Rig(readMs = { 5_000L })
        slow5.now = 1_000
        slow5.watch.ask(AskKind.PREOPEN, 1_000, 1_000, 1_000)
        slow5.watch.step(1_000)
        slow5.now = 6_000
        assertEquals("timeout", (slow5.watch.ask(AskKind.PREOPEN, 1_000, 6_000, 1_000) as ModeAnswer.Unreadable).why)
    }

    @Test
    fun `a decision accepts a read of any length once it completes`() {
        val r = Rig(readMs = { 20_000L })
        r.now = 1_000
        r.watch.ask(AskKind.DECISION, 1_000, 1_000, 1_000)
        r.watch.step(1_000)
        r.now = 21_000
        assertTrue("the decision point stayed open and the long read answers it", r.watch.ask(AskKind.DECISION, 1_000, 21_000, 1_000) is ModeAnswer.Fresh)
    }

    @Test
    fun `a failed read says threw or null, never a mode`() {
        val threw = DirectModeWatch(
            readMode = { ModeReadResult(null, IllegalStateException("x")) }, readWitness = { Witness(null, null, null) }, clock = { 5L },
            hasComposite = false, log = CaptureRecoveryLog { "t" }, manual = true,
        )
        threw.step(5L)
        assertEquals("threw", (threw.ask(AskKind.DECISION, 5L, 5L, 5L) as ModeAnswer.Unreadable).why)
        val nullRead = DirectModeWatch(
            readMode = { ModeReadResult(null, null) }, readWitness = { Witness(null, null, null) }, clock = { 5L },
            hasComposite = false, log = CaptureRecoveryLog { "t" }, manual = true,
        )
        nullRead.step(5L)
        assertEquals("null", (nullRead.ask(AskKind.DECISION, 5L, 5L, 5L) as ModeAnswer.Unreadable).why)
    }

    // ---- T23: the interleaving ----

    @Test
    fun `T23 an old read that completes after the decision point does not answer it, the read that started after does`() {
        lateinit var r: Rig
        val answers = ArrayList<ModeAnswer>()
        r = Rig(
            readMs = { started -> if (started == 8_000L) 2_500L else 500L },
            inRead = { started ->
                if (started == 8_000L) {
                    // The reader asks at t=10 while the read that started at t=8 is still in flight.
                    r.now = 10_000
                    answers += r.watch.ask(AskKind.DECISION, 10_000, 10_000, 10_000)
                    r.now = 10_500
                }
            },
        )
        r.stepAt(8_000)
        assertTrue("the in-flight read answers nothing yet", answers.single() is ModeAnswer.Pending)
        r.now = 10_500
        assertTrue("the old read completed at 10.5 and does not answer: it started before the decision point", r.watch.ask(AskKind.DECISION, 10_000, 10_500, 10_000) is ModeAnswer.Pending)
        r.stepAt(10_500)
        r.now = 11_000
        val f = fresh(r.watch.ask(AskKind.DECISION, 10_000, 11_000, 10_000))
        assertEquals(10_500L, f.startedAtMs)
    }

    @Test
    fun `T23 the deadline belongs to the asker, a publish does not clear it`() {
        val r = Rig(modeAt = { CallMode.IN_CALL })
        r.stepAt(8_000)
        r.now = 10_000
        assertTrue(r.watch.ask(AskKind.DECISION, 10_000, 10_000, 10_000) is ModeAnswer.Pending)
        r.stepAt(8_000) // nothing new is published
        r.now = 13_000
        assertEquals("the limit counts from the decision point, not from the last publish", "late",
            (r.watch.ask(AskKind.DECISION, 10_000, 13_000, 10_000) as ModeAnswer.Unreadable).why)
    }

    // ---- T24: three kinds at once ----

    @Test
    fun `T24 three kinds asked at once are each answered by their own notBefore and none overwrites another`() {
        val r = Rig()
        r.stepAt(1_500)
        r.now = 1_600
        val decision = r.watch.ask(AskKind.DECISION, 1_000, 1_600, 1_000)
        val resume = r.watch.ask(AskKind.RESUME, 1_400, 1_600, 1_600)
        val preopen = r.watch.ask(AskKind.PREOPEN, 1_600, 1_600, 1_600)
        assertTrue(decision is ModeAnswer.Fresh)
        assertTrue(resume is ModeAnswer.Fresh)
        assertTrue("the pre-open needs a read that started at or after 1600", preopen is ModeAnswer.Pending)
        // A later, lower ask of the same kind does not lower the request.
        r.watch.ask(AskKind.PREOPEN, 1_000, 1_600, 1_600)
        r.stepAt(1_750)
        assertTrue(r.watch.ask(AskKind.PREOPEN, 1_600, 1_750, 1_600) is ModeAnswer.Fresh)
    }

    // ---- T25: startedAt is monotonic ----

    @Test
    fun `T25 startedAt is strictly increasing over a thousand steps, a long read among them`() {
        val r = Rig(composite = true, readMs = { started -> if (started in 400_000L..401_999L) 7_000L else 3L })
        var t = 0L
        repeat(1_000) {
            r.now = maxOf(r.now, t)
            r.watch.step(r.now)
            t = r.now + 1_000
        }
        assertTrue("reads: ${r.reads.size}", r.reads.size > 500)
        for (i in 1 until r.reads.size) assertTrue("read $i started ${r.reads[i]} after ${r.reads[i - 1]}", r.reads[i] > r.reads[i - 1])
    }

    // ---- T26: the stuck budget ----

    private fun ticket(at: Long = 0L) = ReadTicket(at)

    @Test
    fun `T26 two stuck reads fill the budget, the expiry at 60 s frees it, and a release frees it at once`() {
        val b = StuckBudgetImpl()
        val t1 = ticket(); val t2 = ticket()
        assertTrue(b.mayStart(0))
        b.markStuck(t1, 0); b.markStuck(t2, 0)
        assertFalse(b.mayStart(1_000))
        assertFalse(b.mayStart(59_999))
        assertTrue("both expired at 60 s", b.mayStart(60_000))
        assertEquals(0, b.stuckCount())

        val u1 = ticket(); val u2 = ticket()
        b.markStuck(u1, 100_000); b.markStuck(u2, 100_000)
        assertFalse(b.mayStart(100_001))
        u1.state.set(ReadTicket.DONE)
        b.unmark(u1)
        assertTrue(b.mayStart(100_002))
    }

    @Test
    fun `T26 a read that finishes after its entry expired changes nothing`() {
        val b = StuckBudgetImpl()
        val t = ticket()
        b.markStuck(t, 0)
        assertTrue(b.mayStart(60_000))
        b.unmark(t)
        assertEquals("no negative count", 0, b.stuckCount())
    }

    @Test
    fun `T26a markStuck inserts before the read returns, unmark then removes it, the count is 0`() {
        val b = StuckBudgetImpl()
        val t = ticket()
        assertTrue(t.state.compareAndSet(ReadTicket.RUNNING, ReadTicket.STUCK))
        b.markStuck(t, 0)
        assertEquals(1, b.stuckCount())
        assertEquals(ReadTicket.STUCK, t.state.getAndSet(ReadTicket.DONE))
        b.unmark(t)
        assertEquals(0, b.stuckCount())
    }

    @Test
    fun `T26b the read returns between the CAS and markStuck, markStuck's re-check removes its own entry and a start is allowed at once`() {
        val b = StuckBudgetImpl(max = 1)
        val t = ticket()
        assertTrue(t.state.compareAndSet(ReadTicket.RUNNING, ReadTicket.STUCK)) // the asker won the CAS ...
        val prev = t.state.getAndSet(ReadTicket.DONE) // ... the read returns and its finally runs ...
        assertEquals(ReadTicket.STUCK, prev)
        b.unmark(t) // ... and finds no entry yet
        b.markStuck(t, 0) // only now does markStuck insert
        assertEquals("a dead entry would hold a slot for 60 s", 0, b.stuckCount())
        assertTrue(b.mayStart(1))
    }

    @Test
    fun `T26 under a real race the count always comes back to 0 and never goes below`() {
        val b = StuckBudgetImpl(max = 1_000_000)
        val barrier = CyclicBarrier(2)
        val failures = AtomicInteger()
        val rounds = 3_000
        val reader = Thread {
            repeat(rounds) { i ->
                try {
                    val t = tickets[i]
                    barrier.await(5, TimeUnit.SECONDS)
                    if (t.state.getAndSet(ReadTicket.DONE) == ReadTicket.STUCK) b.unmark(t)
                    barrier.await(5, TimeUnit.SECONDS)
                } catch (e: Exception) { failures.incrementAndGet() }
            }
        }
        val asker = Thread {
            repeat(rounds) { i ->
                try {
                    val t = tickets[i]
                    t.state.set(ReadTicket.STUCK) // the asker won its CAS before the round
                    barrier.await(5, TimeUnit.SECONDS)
                    b.markStuck(t, 0)
                    barrier.await(5, TimeUnit.SECONDS)
                } catch (e: Exception) { failures.incrementAndGet() }
            }
        }
        reader.start(); asker.start()
        reader.join(30_000); asker.join(30_000)
        assertEquals(0, failures.get())
        assertEquals(0, b.stuckCount())
    }

    private val tickets = List(3_000) { ReadTicket(0L) }

    @Test
    fun `T26 a watch built when the budget is full has no thread and asks stuck, and starts one once the budget frees`() {
        val budget = StuckBudgetImpl()
        val held1 = ticket(); val held2 = ticket()
        val clock = { System.nanoTime() / 1_000_000L }
        budget.markStuck(held1, clock()); budget.markStuck(held2, clock())
        val read = CountDownLatch(1)
        val watch = DirectModeWatch(
            readMode = { read.countDown(); ModeReadResult(CallMode.IN_CALL, null) }, readWitness = { Witness(true, null, null) }, clock = clock,
            hasComposite = false, log = CaptureRecoveryLog { "t" }, budget = budget, manual = false,
        )
        try {
            watch.start()
            val now = clock()
            assertEquals("stuck", (watch.ask(AskKind.DECISION, now, now, now) as ModeAnswer.Unreadable).why)
            assertEquals("no thread, so no read", 1L, read.count)
            held1.state.set(ReadTicket.DONE)
            budget.unmark(held1)
            val later = clock()
            watch.ask(AskKind.DECISION, later, later, later)
            assertTrue("the next ask started the thread and it read", read.await(5, TimeUnit.SECONDS))
        } finally {
            watch.close()
        }
    }

    @Test
    fun `an ask that finds a read in flight for 3 s counts it stuck once, writes the line once, and the budget frees when it returns`() {
        val budget = StuckBudgetImpl()
        lateinit var r: Rig
        r = Rig(
            budget = budget, readMs = { 20_000L },
            inRead = { started ->
                r.now = started + 3_000
                r.watch.ask(AskKind.DECISION, started, r.now, started)
                r.watch.ask(AskKind.DECISION, started, r.now + 10, started)
                assertEquals("counted once", 1, budget.stuckCount())
                r.now = started + 20_000
            },
        )
        r.stepAt(1_000)
        assertEquals("the read returned, its finally un-counted it", 0, budget.stuckCount())
        val text = r.log.drain()
        assertTrue(text, text.contains("direct mode=read=timeout state=start count=1"))
        assertEquals("the line is written once", 1, Regex("direct mode=").findAll(text).count())
    }

    // ---- T27, T28: revoke, and a read that completes after close ----

    @Test
    fun `T27 a revoke clears callEndedAtMs`() {
        val r = Rig(modeAt = { if (it in 1_000L..9_000L) CallMode.NORMAL else CallMode.IN_CALL }, managedAt = { false })
        r.stepAt(0)
        r.watch.demand(true)
        for (t in 1_000..8_000 step 1_000) r.stepAt(t.toLong())
        assertNotNull(r.watch.callEndedAtMs)
        for (t in 9_000..30_000 step 1_000) r.stepAt(t.toLong())
        assertNull(r.watch.callEndedAtMs)
    }

    @Test
    fun `T28 a read that completes after close never reaches the gate or the snapshot, and still un-counts`() {
        val budget = StuckBudgetImpl()
        lateinit var r: Rig
        r = Rig(budget = budget, inRead = { r.watch.close() })
        r.stepAt(1_000)
        assertNull("not published", r.watch.snapshotForTest().sample)
        assertEquals(0, budget.stuckCount())
        assertEquals("closed", (r.watch.ask(AskKind.DECISION, 1_000, 1_000, 1_000) as ModeAnswer.Unreadable).why)
    }

    // ---- the always-on line L5 and L9 ----

    @Test
    fun `L5 slow read is written the first time a read takes 300 ms, and updated in place`() {
        val r = Rig(readMs = { 2_000L })
        r.watch.demand(true)
        r.stepAt(1_000)
        r.now = 3_000
        r.watch.ask(AskKind.DECISION, 1_000, 3_000, 1_000)
        val text = r.log.drain()
        assertTrue(text, text.contains("direct mode=read=slow state=demand count=1 slowestMs=2000"))
        assertFalse(text, text.contains("timeout"))
    }

    @Test
    fun `L9 is written at the first witness read with the package and the probes`() {
        val r = Rig(managedAt = { true })
        r.stepAt(0)
        r.now = 1_000
        r.watch.ask(AskKind.PREOPEN, 1_000, 1_000, 1_000)
        r.stepAt(1_000)
        r.now = 1_001
        r.watch.ask(AskKind.PREOPEN, 1_000, 1_001, 1_000)
        val text = r.log.drain()
        assertTrue(text, text.contains("direct witness=managed=true pkg=root foreign=- vcPlayer=- refusals=0"))
        r.watch.noteRefusal(1_000)
        r.watch.noteRefusal(1_000)
        assertTrue(r.log.drain().contains("refusals=1"))
    }
}
