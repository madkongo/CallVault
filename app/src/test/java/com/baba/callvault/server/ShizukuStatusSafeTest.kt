/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.pm.PackageManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.BoundedCall
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku

/**
 * BabApps #505 (the remaining ANR) and #506: [RecorderBackend.shizukuStatus] is safe for EVERY caller. With a Shizuku server that
 * never answers a ping (kill -STOP), no caller thread, the main thread above all, ever waits on the binder: the ping runs on a bounded
 * worker, and a hung server is "not READY", never a block. The test thread is the Robolectric main thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuStatusSafeTest {

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hung = CountDownLatch(1)
    private val pingOnMain = CopyOnWriteArrayList<Boolean>()
    private val pings = java.util.concurrent.atomic.AtomicInteger()

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        ShizukuStatusRead.forgetForTest()
        mockkStatic(Shizuku::class)
        every { Shizuku.checkSelfPermission() } returns PackageManager.PERMISSION_GRANTED
    }

    @After
    fun tearDown() {
        hung.countDown()
        unmockkAll()
        ShizukuStatusRead.forgetForTest()
        BoundedCall.forgetForTest()
    }

    /** A server whose binder never answers; a real binder call cannot be interrupted, and neither can this one. Capped so a RED run ends. */
    private fun serverHangsOnPing() {
        every { Shizuku.pingBinder() } answers {
            pings.incrementAndGet()
            pingOnMain += (Looper.myLooper() == Looper.getMainLooper())
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while (hung.count > 0 && System.nanoTime() < until) { try { hung.await(1, TimeUnit.SECONDS) } catch (_: InterruptedException) { } }
            false
        }
    }

    @Test
    fun `the main thread never waits on a hung server's ping`() {
        serverHangsOnPing()

        val status = RecorderBackend.shizukuStatus(app) // called on the main thread

        assertEquals(ShizukuStatus.NOT_ANSWERING, status)
        assertEquals("no Shizuku binder call ever ran on the main thread", emptyList<Boolean>(), pingOnMain.filter { it })
    }

    @Test
    fun `a worker caller gets an answer although the server never answers, and the ping ran on another thread`() {
        serverHangsOnPing()
        val result = java.util.concurrent.atomic.AtomicReference<ShizukuStatus?>(null)
        val done = CountDownLatch(1)

        Thread { result.set(RecorderBackend.shizukuStatus(app)); done.countDown() }.apply { isDaemon = true }.start()

        assertTrue("shizukuStatus must return although the ping hangs", done.await(5, TimeUnit.SECONDS))
        assertEquals(ShizukuStatus.NOT_ANSWERING, result.get())
        assertEquals(emptyList<Boolean>(), pingOnMain.filter { it })
    }

    @Test
    fun `a healthy server reads READY and a second read within the cache window asks nothing again`() {
        every { Shizuku.pingBinder() } answers { pings.incrementAndGet(); true }
        val answers = CopyOnWriteArrayList<ShizukuStatus>()
        val done = CountDownLatch(1)
        Thread { answers += RecorderBackend.shizukuStatus(app); answers += RecorderBackend.shizukuStatus(app); done.countDown() }
            .apply { isDaemon = true }.start()

        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(listOf(ShizukuStatus.READY, ShizukuStatus.READY), answers.toList())
        assertEquals("the second read comes from the short cache", 1, pings.get())
    }

    @Test
    fun `a healthy server read on the main thread is answered from the worker's reading, never by a binder call on main`() {
        every { Shizuku.pingBinder() } answers { pings.incrementAndGet(); pingOnMain += (Looper.myLooper() == Looper.getMainLooper()); true }
        val warm = CountDownLatch(1)
        Thread { RecorderBackend.shizukuStatus(app); warm.countDown() }.apply { isDaemon = true }.start()
        assertTrue(warm.await(10, TimeUnit.SECONDS))

        assertEquals(ShizukuStatus.READY, RecorderBackend.shizukuStatus(app))
        assertEquals(emptyList<Boolean>(), pingOnMain.filter { it })
    }

    @Test
    fun `an unanswering server is UNKNOWN in the mode switch, never stopped`() {
        assertEquals(
            ModeSwitchResult.RecorderDidNotStart,
            ModeSwitchResult.of(com.baba.callvault.data.PrivilegedMode.SHIZUKU, connected = false, voipArmed = false, shizuku = ShizukuStatus.NOT_ANSWERING),
        )
    }
}
