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
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** BabApps #563: the worker's coroutine cancel (WorkManager's stop) reaches a blocked download as [DownloadCancel.cancel]. */
class DownloadCancelTest {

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
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!cancel.isCancelled && System.nanoTime() < deadline) Thread.sleep(10)

        assertTrue("the second thread called cancel() although the body never returned", cancel.isCancelled)
    }

    @Test fun `a body that finishes normally does not cancel the download`() = runBlocking {
        val cancel = DownloadCancel()

        assertEquals(7, cancel.whileBlocking { 7 })
        Thread.sleep(100)

        assertFalse(cancel.isCancelled)
    }

    @Test fun `a connection attached after the stop is dropped at once`() {
        val cancel = DownloadCancel().also { it.cancel() }
        val connection = object : java.net.HttpURLConnection(java.net.URL("http://127.0.0.1/")) {
            val disconnected = CountDownLatch(1)
            override fun disconnect() { disconnected.countDown() }
            override fun usingProxy() = false
            override fun connect() {}
        }

        cancel.attach(connection)

        assertTrue(connection.disconnected.await(5, TimeUnit.SECONDS))
    }
}
