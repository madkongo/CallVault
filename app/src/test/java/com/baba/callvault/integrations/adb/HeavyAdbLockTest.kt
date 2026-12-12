/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G06-A (BabApps #436, CH08 / M6): the heavy ADB lock is a named ReentrantLock, never a bare monitor. */
class HeavyAdbLockTest {

    /** Holds [lock] on another thread until the returned latch is counted down. */
    private fun holdOnAnotherThread(lock: HeavyAdbLock, what: String): Pair<Thread, CountDownLatch> {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val t = Thread {
            lock.withLockBlocking(what) { held.countDown(); release.await(10, TimeUnit.SECONDS) }
        }.apply { isDaemon = true; start() }
        assertTrue(held.await(5, TimeUnit.SECONDS))
        return t to release
    }

    @Test
    fun `a free lock is entered at once and released after the block`() {
        val lock = HeavyAdbLock()
        val ran = lock.withLockWaiting("test", stop = { false }, onBusy = { -1 }) { 7 }
        assertEquals(7, ran)
        assertNull(lock.holderName)
        assertFalse(lock.isHeldByCurrentThread)
    }

    @Test
    fun `a caller whose stop fires while another holds the lock returns busy and never runs its block`() {
        val lock = HeavyAdbLock()
        val (holder, release) = holdOnAnotherThread(lock, "the update install")
        try {
            val stopAt = System.nanoTime() + 400_000_000L
            val blockRan = AtomicBoolean(false)
            val busyHolder = AtomicReference<String?>()
            val began = System.nanoTime()
            val result = lock.withLockWaiting("the daemon launch", stop = { System.nanoTime() > stopAt }, onBusy = { h -> busyHolder.set(h); "busy" }) {
                blockRan.set(true); "entered"
            }
            val tookMs = (System.nanoTime() - began) / 1_000_000
            assertEquals("busy", result)
            assertFalse("the block must never run after the stop fired", blockRan.get())
            assertTrue("the busy answer names the holder: ${busyHolder.get()}", busyHolder.get()!!.contains("the update install"))
            assertTrue("gave up within a slice of the stop, took $tookMs ms", tookMs < 1_500)
        } finally {
            release.countDown(); holder.join(5_000)
        }
    }

    @Test
    fun `a caller whose stop has already fired does not enter even a free lock`() {
        val lock = HeavyAdbLock()
        val ran = AtomicBoolean(false)
        val result = lock.withLockWaiting("late", stop = { true }, onBusy = { "busy" }) { ran.set(true); "entered" }
        assertEquals("busy", result)
        assertFalse(ran.get())
    }

    @Test
    fun `with no stop the waiting entry waits for the holder like the old monitor and then runs`() {
        val lock = HeavyAdbLock()
        val (holder, release) = holdOnAnotherThread(lock, "arming")
        val entered = CountDownLatch(1)
        val waiter = Thread { lock.withLockWaiting("the daemon launch", stop = { false }, onBusy = { }) { entered.countDown() } }
            .apply { isDaemon = true; start() }
        assertFalse("must not enter while held", entered.await(600, TimeUnit.MILLISECONDS))
        release.countDown()
        assertTrue("enters once released", entered.await(5, TimeUnit.SECONDS))
        holder.join(5_000); waiter.join(5_000)
    }

    @Test
    fun `the lock is re-entrant across both entries, as arming inside a launch needs`() {
        val lock = HeavyAdbLock()
        val inner = lock.withLockWaiting("the daemon launch", stop = { false }, onBusy = { "busy" }) {
            assertTrue(lock.isHeldByCurrentThread)
            lock.withLockBlocking("arming the loopback listener") {
                assertTrue(lock.holderName!!.contains("arming the loopback listener"))
                "armed"
            }.also { assertTrue("the outer holder is named again after the inner block", lock.holderName!!.contains("the daemon launch")) }
        }
        assertEquals("armed", inner)
        assertNull(lock.holderName)
    }

    @Test
    fun `the two entries exclude each other across threads`() {
        val lock = HeavyAdbLock()
        val inside = AtomicInteger()
        val maxInside = AtomicInteger()
        val threads = (1..6).map { i ->
            Thread {
                repeat(20) {
                    val body = { val now = inside.incrementAndGet(); maxInside.accumulateAndGet(now) { a, b -> maxOf(a, b) }; Thread.sleep(1); inside.decrementAndGet() }
                    if (i % 2 == 0) lock.withLockBlocking("b$i") { body() } else lock.withLockWaiting("w$i", stop = { false }, onBusy = { }) { body() }
                }
            }.apply { start() }
        }
        threads.forEach { it.join(20_000) }
        assertEquals(1, maxInside.get())
    }

    @Test
    fun `an interrupt while waiting does not abort the wait, and the flag is kept for the block`() {
        val lock = HeavyAdbLock()
        val (holder, release) = holdOnAnotherThread(lock, "holder")
        val sawInterrupt = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val waiter = Thread {
            lock.withLockWaiting("w", stop = { false }, onBusy = { }) { sawInterrupt.set(Thread.currentThread().isInterrupted); entered.countDown() }
        }.apply { isDaemon = true; start() }
        Thread.sleep(300)
        waiter.interrupt()
        assertFalse("still waiting after the interrupt", entered.await(400, TimeUnit.MILLISECONDS))
        release.countDown()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue("the interrupt is not swallowed", sawInterrupt.get())
        holder.join(5_000); waiter.join(5_000)
    }

    @Test
    fun `a block that throws releases the lock`() {
        val lock = HeavyAdbLock()
        runCatching { lock.withLockBlocking("thrower") { error("boom") } }
        assertNull(lock.holderName)
        val other = AtomicBoolean(false)
        Thread { lock.withLockWaiting("next", stop = { false }, onBusy = { }) { other.set(true) } }.apply { start(); join(5_000) }
        assertTrue(other.get())
    }

    @Test
    fun `a stop that fires as the lock is taken releases it and never runs the block`() {
        val lock = HeavyAdbLock()
        var asks = 0
        val ran = AtomicBoolean(false)
        // The first ask (before the try) says go on; every later ask says stop: the stop fired during the last slice.
        val result = lock.withLockWaiting("late stop", stop = { asks++ > 0 }, onBusy = { "busy" }) { ran.set(true); "entered" }
        assertEquals("busy", result)
        assertFalse("the block never runs after the stop fired", ran.get())
        assertFalse("the lock was released", lock.isHeldByCurrentThread)
        assertNull(lock.holderName)
        val other = AtomicBoolean(false)
        Thread { lock.withLockBlocking("next") { other.set(true) } }.apply { start(); join(5_000) }
        assertTrue("another thread can take it", other.get())
    }

    @Test
    fun `a stop that throws right after the lock is taken never leaks the lock`() {
        val lock = HeavyAdbLock()
        var asks = 0
        runCatching { lock.withLockWaiting("throwing stop", stop = { if (asks++ > 0) error("stop threw") else false }, onBusy = { }) { } }
        assertFalse("the lock is not left held", lock.isHeldByCurrentThread)
        val other = AtomicBoolean(false)
        Thread { lock.withLockWaiting("next", stop = { false }, onBusy = { }) { other.set(true) } }.apply { start(); join(5_000) }
        assertTrue("another thread can take it", other.get())
    }
}
