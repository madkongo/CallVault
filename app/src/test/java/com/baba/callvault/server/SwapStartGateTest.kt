/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G13 §3.6: a successor swap and a capture start are mutually exclusive, and neither waits for the other. */
class SwapStartGateTest {

    @After fun tearDown() { SwapStartGate.endSwap() }

    private fun recorder(alive: Boolean): IRecorderService {
        val binder = mockk<android.os.IBinder>(relaxed = true)
        every { binder.isBinderAlive } returns alive
        every { binder.pingBinder() } returns alive
        return mockk<IRecorderService>(relaxed = true).also { every { it.asBinder() } returns binder }
    }

    @Test fun `a swap is refused at once while a start is in progress`() {
        val inStart = CountDownLatch(1); val release = CountDownLatch(1)
        val starter = Thread { SwapStartGate.start(recorder(true), held = { null }) { inStart.countDown(); release.await(); 1 } }
        starter.start(); assertTrue(inStart.await(2, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        assertFalse("no wait: the swap's try fails", SwapStartGate.tryBeginSwap())
        assertTrue("never waited", (System.nanoTime() - t0) / 1_000_000 < 500)
        release.countDown(); starter.join(2000)
        assertTrue("free again", SwapStartGate.tryBeginSwap())
    }

    @Test fun `a swap through the real arrival path is refused busy when a start holds the gate`() {
        val inStart = CountDownLatch(1); val release = CountDownLatch(1)
        val starter = Thread { SwapStartGate.start(recorder(true), held = { null }) { inStart.countDown(); release.await(); 1 } }
        starter.start(); assertTrue(inStart.await(2, TimeUnit.SECONDS))
        var refusedWhy: SuccessorArrival.RefuseWhy? = null; var armed = false; var killed = false
        val verdict = SuccessorArrival.handle(
            nonce = "n", consume = { true }, busyReason = { null }, killOthers = { killed = true }, arm = { armed = true },
            refuse = { refusedWhy = it },
        )
        assertEquals(SuccessorArrival.Verdict.REFUSED_BUSY, verdict)
        assertEquals(SuccessorArrival.RefuseWhy.START_IN_PROGRESS, refusedWhy)
        assertFalse(armed); assertFalse(killed); assertFalse("the swap flag is not left set", SuccessorArrival.swapping)
        release.countDown(); starter.join(2000)
    }

    @Test fun `a start that arrives during a swap proceeds after the wait, never refused`() {
        assertTrue(SwapStartGate.tryBeginSwap())
        var polls = 0
        val result = Thread.currentThread().let {
            // The swap lock is held by THIS thread, so a read here is a downgrade and does not wait.
            SwapStartGate.start(recorder(true), held = { null }, swapping = { polls++ < 2 }, sleep = {}) { "started" }
        }
        assertEquals("started", result)
    }

    @Test fun `another thread's start waits out the swap grace and then proceeds`() {
        assertTrue(SwapStartGate.tryBeginSwap())
        var result: String? = null
        val t = Thread { result = SwapStartGate.start(recorder(true), held = { null }, swapping = { false }, sleep = {}) { "started" } }
        t.start(); t.join(SwapStartGate.START_WAIT_MS + 3000)
        assertEquals("started", result)
    }

    @Test fun `the start uses the held recorder when its own binder died in a swap`() {
        val dead = recorder(false); val live = recorder(true); val alsoLive = recorder(true)
        assertSame(live, SwapStartGate.current(dead, held = { live }))
        assertSame("the same binder is kept", alsoLive, SwapStartGate.current(alsoLive, held = { alsoLive }))
        assertSame(dead, SwapStartGate.current(dead, held = { null }))
    }

    @Test fun `a start that waited out a swap runs on the successor even while the old binder still answers (design 3-6)`() {
        // After an accepted swap the old recorder is only signalled, so for a few ms it can still be alive: the held, replacing recorder must win.
        val oldStillAlive = recorder(true); val successor = recorder(true)
        assertSame(successor, SwapStartGate.current(oldStillAlive, held = { successor }))
    }

    @Test fun `a held recorder that does not answer is not preferred over a passed one that does`() {
        val passed = recorder(true); val heldDead = recorder(false)
        assertSame(passed, SwapStartGate.current(passed, held = { heldDead }))
    }

    @Test fun `a bounded read that does not finish is unknown, not done`() {
        assertEquals(true, SwapStartGate.bounded(500) { true })
        assertNull(SwapStartGate.bounded(50) { Thread.sleep(2000); true })
    }

    @Test fun `an old recorder that could not be ended refuses the successor and leaves it unarmed`() {
        var armed = false; var refusedWhy: SuccessorArrival.RefuseWhy? = null
        val verdict = SuccessorArrival.handle(
            nonce = "n", consume = { true }, busyReason = { null }, killOthers = { throw SuccessorArrival.OldRecorderAlive() }, arm = { armed = true },
            refuse = { refusedWhy = it },
        )
        assertEquals(SuccessorArrival.Verdict.REFUSED_BUSY, verdict)
        assertEquals(SuccessorArrival.RefuseWhy.OLD_NOT_ENDED, refusedWhy)
        assertFalse(armed)
        assertTrue("the gate is released", SwapStartGate.tryBeginSwap())
    }
}
