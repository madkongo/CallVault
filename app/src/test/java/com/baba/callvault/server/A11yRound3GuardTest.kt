/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.VoipCallCandidates.RawCap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522 round 3: the guard's suspension, its feeder gate, and list jobs that must never starve it. */
class A11yRound3GuardTest {
    private class Fake(var list: MutableList<Int>, val block: CountDownLatch? = null) : A11yUidAccess {
        override fun readDump(): String? {
            block?.await(10, TimeUnit.SECONDS)
            return if (list.isEmpty()) "\tAccessibility UIDs: No UIDs present." else
                "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n")
        }
        override fun write(uids: List<Int>): Int { list = uids.toMutableList(); return 0 }
    }

    private class Queue { val jobs = ArrayList<Runnable>(); fun post(d: Long, r: Runnable) { jobs += r }; fun drain() { while (jobs.isNotEmpty()) jobs.removeAt(0).run() } }

    // ---- 1: a suspension is not a silenced call app ----

    @Test fun `a suspended capture is never read by the guard, so it never gives up`() {
        var mayHold = false
        var released = 0; var reopened = 0; val gaveUp = ArrayList<Int>()
        val kit = NearGuardKit(
            A11yHold(Fake(mutableListOf()), { 0L }), { listOf(RawCap(10500, 1, true, true)) }, { 10500 }, { false },
            { released++ }, { reopened++; true }, { gaveUp += it }, mayHold = { mayHold }, hasNear = { true },
        )
        assertFalse(kit.tickOnWorker(1_000L) { null })
        assertEquals(0, released); assertEquals(0, reopened); assertTrue(gaveUp.isEmpty())
        mayHold = true
        assertTrue("once the capture runs again the guard acts", kit.tickOnWorker(2_000L) { null })
    }

    @Test fun `with our near capture gone the guard does not read either`() {
        var released = 0
        val kit = NearGuardKit(
            A11yHold(Fake(mutableListOf()), { 0L }), { listOf(RawCap(10500, 1, true, true)) }, { 10500 }, { false },
            { released++ }, { true }, {}, mayHold = { true }, hasNear = { false },
        )
        assertFalse(kit.tickOnWorker(1_000L) { null })
        assertEquals(0, released)
    }

    // ---- 2: the far feeder keeps writing during an act ----

    @Test fun `only the near feeder waits while the guard acts`() {
        val h = A11yHold(Fake(mutableListOf()), { 0L })
        h.guardActing(true)
        assertTrue(h.feederWaits(near = true))
        assertFalse("the far side keeps writing during an act", h.feederWaits(near = false))
        h.guardActing(false); h.stopRetakes()
        assertTrue(h.feederWaits(near = true)); assertTrue(h.feederWaits(near = false))
    }

    // ---- 3: list jobs never starve the guard ----

    @Test fun `a list job that blocks does not delay the guard's release`() {
        val gate = CountDownLatch(1)
        val worker = A11yWorker()
        val hold = A11yHold(Fake(mutableListOf(10320), gate), { 0L }, 0L, worker::post)
        val released = CountDownLatch(1)
        val kit = NearGuardKit(hold, { listOf(RawCap(10500, 1, true, true)) }, { 10500 }, { false }, { released.countDown() }, { true }, {})
        try {
            hold.confirmOn(A11yWord.NEAR_SILENCED) // posts a re-assert that blocks in the read
            Thread.sleep(100)
            val start = System.nanoTime()
            worker.every(20) { kit.tickOnWorker(1_000L) { null } }
            assertTrue("released within 300 ms though a list job blocks", released.await(300, TimeUnit.MILLISECONDS))
            assertTrue((System.nanoTime() - start) / 1_000_000 < 600)
        } finally { gate.countDown(); worker.shutdown() }
    }

    @Test fun `at most one re-assert job is pending however often the evidence repeats`() {
        var now = 0L
        val q = Queue()
        val h = A11yHold(Fake(mutableListOf(10320)), { now }, 0L, q::post)
        repeat(200) { now += 1_000; h.confirmOn(A11yWord.NEAR_SILENCED); h.confirmOn(A11yWord.ZERO_RUN) }
        assertEquals(1, q.jobs.size)
        q.drain()
        now += 3_000; h.confirmOn(A11yWord.NEAR_SILENCED)
        assertEquals("after it ran, the next evidence may ask again", 1, q.jobs.size)
    }
}
