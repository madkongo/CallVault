/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callswitch

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 (BabApps #393): the `cv-route` thread. Latches, never sleeps for a result. */
class RouteLoopTest {
    @Test(timeout = 20_000) fun `the loop runs on a thread named cv-route and a poke ticks at once, long before the period`() {
        val names = ArrayList<String>(); val latch = CountDownLatch(1)
        val loop = RouteLoop({ names += Thread.currentThread().name; latch.countDown() }, periodMs = 60_000)
        loop.start(); loop.poke()
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        loop.stop()
        assertEquals("cv-route", names.first())
    }

    @Test(timeout = 20_000) fun `a tick that throws is reported and the loop ticks again`() {
        val n = AtomicInteger(); val failed = AtomicInteger(); val done = CountDownLatch(2)
        val loop = RouteLoop({ val i = n.incrementAndGet(); done.countDown(); if (i == 1) throw IllegalStateException("bad read") }, periodMs = 10, onTickFailed = { failed.incrementAndGet() })
        loop.start()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        loop.stop()
        assertEquals(1, failed.get())
    }

    @Test(timeout = 20_000) fun `after stop no further tick runs and a stopped loop does not start again`() {
        val n = AtomicInteger(); val first = CountDownLatch(1)
        val loop = RouteLoop({ n.incrementAndGet(); first.countDown() }, periodMs = 10)
        loop.start(); assertTrue(first.await(10, TimeUnit.SECONDS))
        loop.stop(); assertTrue(loop.isStopped)
        val seen = n.get()
        Thread.sleep(80)
        assertTrue("at most the tick that was already running", n.get() <= seen + 1)
        loop.start(); loop.poke(); Thread.sleep(50)
        assertFalse(n.get() > seen + 1)
    }

    @Test(timeout = 20_000) fun `pokes while a tick runs collapse into one pending wake`() {
        val n = AtomicInteger(); val inside = CountDownLatch(1); val release = CountDownLatch(1)
        val loop = RouteLoop({ if (n.incrementAndGet() == 1) { inside.countDown(); release.await(10, TimeUnit.SECONDS) } }, periodMs = 60_000)
        loop.start(); loop.poke()
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        repeat(50) { loop.poke() }
        release.countDown()
        Thread.sleep(150)
        loop.stop()
        assertEquals("one tick for the first poke, one for all the rest", 2, n.get())
    }

    @Test(timeout = 20_000) fun `awaitStopped waits, bounded, for a tick that is still running after stop`() {
        val inside = CountDownLatch(1); val release = CountDownLatch(1)
        val loop = RouteLoop({ inside.countDown(); release.await(10, TimeUnit.SECONDS) }, periodMs = 60_000)
        loop.start(); loop.poke()
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        loop.stop()
        assertFalse("the tick is still in flight: the wait gives up at its bound", loop.awaitStopped(100))
        release.countDown()
        assertTrue("and once the tick is over the loop has ended", loop.awaitStopped(5_000))
    }

    @Test fun `awaitStopped on a loop that never ran is true at once`() {
        assertTrue(RouteLoop({}, periodMs = 10).awaitStopped(10))
    }
}
