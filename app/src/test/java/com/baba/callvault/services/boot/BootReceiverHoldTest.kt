/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N2-019 (design W3-G07 §4.3, the receiver's own bound): the count runs under the boot broadcast's goAsync hold. A call-log provider that
 * ignores its cancellation must not keep that hold until the system's ANR deadline: the broadcast is finished at [BootReceiver.COUNT_HOLD_MS]
 * at the latest, exactly once, whichever of the work and the deadline comes first.
 */
class BootReceiverHoldTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun tearDown() = scope.cancel()

    @Test fun `a work that hangs does not hold the broadcast past the deadline`() {
        val finished = CountDownLatch(1)
        val release = CountDownLatch(1)
        BootReceiver.runHeld(scope, holdMs = 50, finish = { finished.countDown() }) {
            // Bounded, so a broken deadline fails this test instead of hanging it.
            release.await(30, TimeUnit.SECONDS)
        }
        assertTrue("the broadcast was never finished", finished.await(30, TimeUnit.SECONDS))
        release.countDown()
    }

    @Test fun `a work that ends first finishes the broadcast once, and the deadline does not finish it again`() {
        val finishes = AtomicInteger(0)
        val done = CountDownLatch(1)
        BootReceiver.runHeld(scope, holdMs = 200, finish = { finishes.incrementAndGet(); done.countDown() }) { }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        // Let the deadline pass: the second finish() would throw in the system ("already finished").
        val after = CountDownLatch(1)
        after.await(400, TimeUnit.MILLISECONDS)
        assertEquals(1, finishes.get())
    }

    @Test fun `a work that hangs past the deadline says so once`() {
        val said = AtomicInteger(0)
        val finished = CountDownLatch(1)
        val release = CountDownLatch(1)
        val saidLatch = CountDownLatch(1)
        BootReceiver.runHeld(scope, holdMs = 50, finish = { finished.countDown() }, onDeadline = { said.incrementAndGet(); saidLatch.countDown() }) {
            release.await(30, TimeUnit.SECONDS)
        }
        assertTrue(finished.await(30, TimeUnit.SECONDS))
        // The line is said right after finish(): wait for it with a latch, not a fixed sleep (a loaded Mac made 200 ms too short).
        assertTrue("the deadline line was never said", saidLatch.await(30, TimeUnit.SECONDS))
        assertEquals(1, said.get())
        release.countDown()
    }

    @Test fun `a work that ends in time does not say the hold was released`() {
        val said = AtomicInteger(0)
        val done = CountDownLatch(1)
        BootReceiver.runHeld(scope, holdMs = 200, finish = { done.countDown() }, onDeadline = { said.incrementAndGet() }) { }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        CountDownLatch(1).await(400, TimeUnit.MILLISECONDS)
        assertEquals(0, said.get())
    }
}
