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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #407 review: a bounded call that really bounds, one in flight per name, and every failure said. */
class BoundedCallTest {

    private val lines = mutableListOf<String>()
    private val log: (com.baba.callvault.utils.safelog.SafeLine) -> Unit = { synchronized(lines) { lines += it.render() } }
    private val release = CountDownLatch(1)

    /** A hung binder call: it does not react to an interrupt, only to the end of the test. */
    private fun hang(): String {
        while (release.count > 0) { try { release.await(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { } }
        return "late"
    }

    @After
    fun tearDown() {
        release.countDown()
        BoundedCall.forgetForTest()
    }

    @Test
    fun `a finished call returns its value`() {
        val r = BoundedCall.run(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-done") { "x" }
        assertEquals(BoundedResult.Done("x"), r)
    }

    @Test
    fun `a call that returns nothing is told apart from a timeout and from a throw`() {
        assertEquals(BoundedResult.NoValue, BoundedCall.run<String>(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-null") { null })
        val threw = BoundedCall.run<String>(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-throw") { error("boom") }
        assertTrue(threw is BoundedResult.Threw)
        assertEquals(BoundedResult.TimedOut, BoundedCall.run<String>(BoundedName.CAND_REFLECT, 100, log, slot = "t-slow") { release.await(); "late" })
    }

    @Test
    fun `every throwable is logged with its class and message`() {
        BoundedCall.run<String>(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-log") { throw IllegalStateException("kaboom") }
        BoundedCall.run<String>(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-log-err") { throw NoClassDefFoundError("gone") }
        val all = synchronized(lines) { lines.joinToString("\n") }
        // G12-B r4: the class and where in our code, never the message (the line reaches TransportTimeline).
        assertTrue(all, all.contains("IllegalStateException (at ") && !all.contains("kaboom"))
        assertTrue(all, all.contains("NoClassDefFoundError (") && !all.contains("gone"))
    }

    @Test
    fun `a call that is still running blocks the next one of the same name, at once, and says so`() {
        assertEquals(BoundedResult.TimedOut, BoundedCall.run<String>(BoundedName.CAND_REFLECT, 100, log, slot = "t-busy") { hang() })
        val started = System.nanoTime()
        val second = BoundedCall.run(BoundedName.CAND_REFLECT, 5_000, log, slot = "t-busy") { "never runs" }
        assertEquals(BoundedResult.Busy, second)
        assertTrue("returned at once", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_000)
        assertTrue(synchronized(lines) { lines.any { it.contains(BoundedName.CAND_REFLECT.key) && it.contains("still running") } })
    }

    @Test
    fun `runningCount counts a name in every slot and no other name`() {
        assertEquals(0, BoundedCall.runningCount(BoundedName.CAND_REFLECT))
        BoundedCall.run<String>(BoundedName.CAND_REFLECT, 100, log, slot = "c-1") { hang() }
        BoundedCall.run<String>(BoundedName.CAND_REFLECT, 100, log, slot = "c-2") { hang() }
        BoundedCall.run<String>(BoundedName.CAND_REFLECT, 100, log) { hang() }
        assertEquals(3, BoundedCall.runningCount(BoundedName.CAND_REFLECT))
        assertEquals(0, BoundedCall.runningCount(BoundedName.WD_EVIDENCE))
    }

    @Test
    fun `a name is free again when its hung call ends, and other names are never held`() {
        BoundedCall.run<String>(BoundedName.CAND_REFLECT, 100, log, slot = "t-free") { hang() }
        assertEquals(BoundedResult.Done(1), BoundedCall.run(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-other") { 1 })
        release.countDown()
        var r: BoundedResult<Int> = BoundedResult.Busy
        val deadline = System.currentTimeMillis() + 3_000
        while (r == BoundedResult.Busy && System.currentTimeMillis() < deadline) {
            r = BoundedCall.run(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-free") { 2 }
            if (r == BoundedResult.Busy) Thread.sleep(20)
        }
        assertEquals(BoundedResult.Done(2), r)
    }

    @Test
    fun `a resource opened after the caller gave up is closed at once, not leaked`() {
        val opened = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val gate = AtomicBoolean(false)
        val r = BoundedCall.runWithResource<AutoCloseable, String>(
            BoundedName.CAND_REFLECT, 100, log, slot = "t-late-open",
            // An open that cannot be interrupted, like libadb's wait for the OKAY.
            open = { while (!gate.get()) { try { Thread.sleep(5) } catch (_: InterruptedException) { } }; opened.countDown(); AutoCloseable { closed.set(true) } },
            use = { "used" },
        )
        assertEquals(BoundedResult.TimedOut, r)
        gate.set(true) // the open finishes only now, after the timeout
        assertTrue(opened.await(2, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 2_000
        while (!closed.get() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("the late resource must be closed", closed.get())
    }

    @Test
    fun `a resource held when the caller gives up is closed by the caller`() {
        val closed = AtomicInteger(0)
        val r = BoundedCall.runWithResource<AutoCloseable, String>(
            BoundedName.CAND_REFLECT, 100, log, slot = "t-held",
            open = { AutoCloseable { closed.incrementAndGet() } },
            use = { release.await(); "late" },
        )
        assertEquals(BoundedResult.TimedOut, r)
        assertEquals("closed exactly once", 1, closed.get())
    }

    @Test
    fun `a resource is closed once on the normal path`() {
        val closed = AtomicInteger(0)
        val r = BoundedCall.runWithResource<AutoCloseable, String>(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-normal", open = { AutoCloseable { closed.incrementAndGet() } }, use = { "ok" })
        assertEquals(BoundedResult.Done("ok"), r)
        assertEquals(1, closed.get())
    }

    @Test
    fun `an interrupt while waiting runs the same teardown, keeps the interrupt and gives no value`() {
        val closed = AtomicInteger(0)
        var result: BoundedResult<String>? = null
        var interruptedAfter = false
        val caller = Thread {
            result = BoundedCall.runWithResource<AutoCloseable, String>(
                BoundedName.CAND_REFLECT, 30_000, log, slot = "t-interrupt",
                open = { AutoCloseable { closed.incrementAndGet() } },
                use = { release.await(); "late" },
            )
            interruptedAfter = Thread.currentThread().isInterrupted
        }
        caller.start()
        Thread.sleep(300)
        caller.interrupt()
        caller.join(5_000)
        assertFalse(caller.isAlive)
        assertEquals(BoundedResult.TimedOut, result)
        assertTrue("the interrupt is not swallowed", interruptedAfter)
        assertEquals(1, closed.get())
    }

    @Test
    fun `a call may queue briefly for the slot instead of being skipped`() {
        val first = Thread { BoundedCall.run(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-queue") { Thread.sleep(300); "a" } }.apply { start() }
        Thread.sleep(80)
        val second = BoundedCall.run(BoundedName.CAND_REFLECT, 2_000, log, queueMs = 2_000, slot = "t-queue") { "b" }
        first.join()
        assertEquals(BoundedResult.Done("b"), second)
    }

    @Test
    fun `a call that waited for the slot and never got it is busy`() {
        BoundedCall.run<String>(BoundedName.CAND_REFLECT, 100, log, slot = "t-queue-hung") { hang() }
        val started = System.nanoTime()
        val second = BoundedCall.run(BoundedName.CAND_REFLECT, 2_000, log, queueMs = 300, slot = "t-queue-hung") { "b" }
        assertEquals(BoundedResult.Busy, second)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) in 250..2_000)
    }

    @Test
    fun `the busy line is written once, not for every skipped call`() {
        BoundedCall.run<String>(BoundedName.CAND_REFLECT, 100, log, slot = "t-spam") { hang() }
        repeat(5) { BoundedCall.run(BoundedName.CAND_REFLECT, 2_000, log, slot = "t-spam") { "x" } }
        assertEquals(1, synchronized(lines) { lines.count { it.contains(BoundedName.CAND_REFLECT.key) && it.contains("still running") } })
    }
}
