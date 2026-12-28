/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** BabApps #563: the worker's coroutine cancel (WorkManager's stop) reaches a blocked download as [DownloadCancel.cancel]. */
class DownloadCancelTest {

    /** Android's rule: disconnect() on a connection that has not connected yet does nothing. */
    private class FakeConnection : java.net.HttpURLConnection(java.net.URL("http://127.0.0.1/")) {
        val connected = AtomicBoolean(false)
        val dropped = CountDownLatch(1)
        override fun disconnect() { if (connected.get()) dropped.countDown() }
        override fun usingProxy() = false
        override fun connect() { connected.set(true) }
    }

    private fun awaitTimedWait(thread: Thread) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (thread.state != Thread.State.TIMED_WAITING) {
            check(System.nanoTime() < deadline) { "the thread never reached its timed wait" }
            Thread.onSpinWait()
        }
    }

    @Test fun `cancelling the coroutine cancels the download while its blocking body is still blocked`() = runBlocking {
        val cancel = DownloadCancel()
        val inside = CountDownLatch(1)
        val job = async(Dispatchers.Default, start = CoroutineStart.DEFAULT) {
            cancel.whileBlocking {
                inside.countDown()
                // stands for a blocked read(): returns only when the download is told to stop
                cancel.sleepUnlessCancelled(30_000L)
            }
        }
        assertTrue(inside.await(5, TimeUnit.SECONDS))

        job.cancel()

        assertTrue("the second thread called cancel() although the body never returned", cancel.sleepUnlessCancelled(5_000L))
        assertTrue(cancel.isCancelled)
    }

    @Test fun `a stop that lands before the watcher is dispatched still cancels the download`() = runBlocking {
        repeat(100) { round ->
            val cancel = DownloadCancel()
            val parent = Job()
            val launched = launch(parent + Dispatchers.Default) {
                cancel.whileBlocking {
                    parent.cancel() // WorkManager's stop arrives the instant the body starts
                    cancel.sleepUnlessCancelled(500L)
                }
            }
            launched.join()
            assertTrue("round $round: a stop before the watcher was dispatched never reached cancel()", cancel.isCancelled)
        }
    }

    @Test fun `a body that finishes normally does not cancel the download`() = runBlocking {
        val cancel = DownloadCancel()

        assertEquals(7, cancel.whileBlocking { 7 })
        withContext(Dispatchers.IO) { } // the watcher's own finish has run on the same pool by now

        assertFalse(cancel.isCancelled)
    }

    @Test fun `a connection attached after the stop is refused with a stop and never sent on`() {
        val cancel = DownloadCancel().also { it.cancel() }
        val connection = FakeConnection()

        assertThrows(IOException::class.java) { cancel.attach(connection) }

        assertFalse("nothing was sent on it", connection.connected.get())
    }

    @Test fun `a connection attached before the stop is dropped by the stop once it is connected`() {
        val cancel = DownloadCancel()
        val connection = FakeConnection()
        cancel.attach(connection)
        connection.connect()

        cancel.cancel()

        assertTrue(connection.dropped.await(5, TimeUnit.SECONDS))
    }

    @Test fun `detaching after the stop does not throw`() {
        val cancel = DownloadCancel().also { it.cancel() }

        cancel.attach(null)
    }

    @Test fun `an interrupt while backing off is a stop, and the interrupt is consumed`() {
        val cancel = DownloadCancel()
        val result = AtomicBoolean(false)
        val flagAfter = AtomicBoolean(true)
        val thread = Thread {
            result.set(cancel.sleepUnlessCancelled(30_000L))
            flagAfter.set(Thread.currentThread().isInterrupted)
        }.apply { isDaemon = true; start() }
        awaitTimedWait(thread)

        thread.interrupt()
        thread.join(5_000)

        assertTrue(result.get())
        assertTrue("an interrupted run is a stopped run", cancel.isCancelled)
        assertFalse("the interrupt is not left set for the code that reports the stop", flagAfter.get())
    }

    @Test fun `one bad network reading is looked at again, and a good second reading goes on`() {
        val reads = AtomicInteger()
        val cancel = DownloadCancel(networkAllowed = { reads.incrementAndGet() > 1 }, recheckDelayMs = 1L)

        assertFalse(cancel.stopIfNetworkNotAllowed())

        assertEquals(2, reads.get())
        assertFalse(cancel.pausedForNetwork)
        assertFalse(cancel.isCancelled)
    }

    @Test fun `two bad readings in a row pause the download`() {
        val reads = AtomicInteger()
        val cancel = DownloadCancel(networkAllowed = { reads.incrementAndGet(); false }, recheckDelayMs = 1L)

        assertTrue(cancel.stopIfNetworkNotAllowed())

        assertEquals(2, reads.get())
        assertTrue(cancel.pausedForNetwork)
    }

    @Test fun `a stop during the second look ends it without a pause`() {
        val cancel = DownloadCancel(networkAllowed = { false }, recheckDelayMs = 30_000L)
        val result = AtomicBoolean(false)
        val thread = Thread { result.set(cancel.stopIfNetworkNotAllowed()) }.apply { isDaemon = true; start() }
        awaitTimedWait(thread)

        cancel.cancel()
        thread.join(5_000)

        assertTrue(result.get())
        assertFalse("the system stopped it, the network did not", cancel.pausedForNetwork)
    }
}
