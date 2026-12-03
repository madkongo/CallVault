/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Looper
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.utils.SetupLog
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku

/**
 * BabApps #505: leaving Shizuku mode while the Shizuku server is hung (kill -STOP) must not put a Shizuku binder call on the main
 * thread. `unbindUserService` runs on main (Shizuku's connection set is only safe there), so it is asked for only after a bounded
 * ping on a worker says the server answers. Three outcomes: answered (unbind), dead (no server: nothing owed, no WARN), hung (owed, WARN).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuStopHungServerTest {

    private val hung = CountDownLatch(1)
    private val realOffMain = ShizukuBackend.offMain

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        ShizukuBackend.resetOwedRemovalForTest()
        mockkStatic(Shizuku::class)
        mockkObject(SetupLog)
        every { Shizuku.checkSelfPermission() } returns PackageManager.PERMISSION_GRANTED
        every { Shizuku.unbindUserService(any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        hung.countDown()
        ShizukuBackend.offMain = realOffMain
        unmockkAll()
        ShizukuBackend.resetOwedRemovalForTest()
    }

    private fun serverHangsOnPing() {
        every { Shizuku.pingBinder() } answers {
            // A binder call cannot be interrupted: neither can this one, until the server "wakes".
            while (hung.count > 0) { try { hung.await(30, TimeUnit.SECONDS) } catch (_: InterruptedException) { } }
            false
        }
    }

    /** A stop as the switch worker makes it: off the main thread. Returns whether it came back in time. */
    private fun stopOnWorker(remove: Boolean = true): Boolean {
        val returned = CountDownLatch(1)
        Thread { ShizukuBackend.stop(remove); returned.countDown() }.apply { isDaemon = true }.start()
        val ok = returned.await(10, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        return ok
    }

    @Test
    fun `a hung server is owed and never unbound on main, and the worker comes back`() {
        serverHangsOnPing()
        assertTrue("stop() must return although Shizuku never answers", stopOnWorker())
        verify(exactly = 0) { Shizuku.unbindUserService(any(), any(), any()) }
        assertTrue(ShizukuBackend.removalOwed())
    }

    @Test
    fun `a dead server (not installed or not running) owes nothing, says nothing and keeps no thread`() {
        every { Shizuku.pingBinder() } returns false
        assertTrue(stopOnWorker())
        assertFalse("a phone without Shizuku must not owe a removal", ShizukuBackend.removalOwed())
        verify(exactly = 0) { Shizuku.unbindUserService(any(), any(), any()) }
        verify(exactly = 0) { SetupLog.w(any(), any(), any()) }
        assertFalse("no ping thread is left behind", BoundedCall.isRunning(BoundedName.SHIZUKU_PING))
    }

    @Test
    fun `a dead server after a hung one clears what was owed`() {
        serverHangsOnPing()
        stopOnWorker()
        hung.countDown()
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns false
        stopOnWorker()
        assertFalse(ShizukuBackend.removalOwed())
    }

    @Test
    fun `repeated stops with the ping still pinned start no second ping thread and stay owed`() {
        serverHangsOnPing()
        stopOnWorker()
        assertTrue(BoundedCall.isRunning(BoundedName.SHIZUKU_PING))
        assertEquals(1, BoundedCall.runningCount(BoundedName.SHIZUKU_PING))
        stopOnWorker()
        stopOnWorker()
        assertEquals("one pinned ping, never a pile", 1, BoundedCall.runningCount(BoundedName.SHIZUKU_PING))
        assertTrue(ShizukuBackend.removalOwed())
        verify(exactly = 0) { Shizuku.unbindUserService(any(), any(), any()) }
    }

    @Test
    fun `the owed removal is paid once when the server answers again, and a third stop pays nothing`() {
        serverHangsOnPing()
        stopOnWorker()
        hung.countDown()
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns true

        stopOnWorker()
        stopOnWorker()

        verify(exactly = 2) { Shizuku.unbindUserService(any(), any(), true) } // two stops, each one unbind: the owed flag adds none
        assertFalse(ShizukuBackend.removalOwed())
    }

    @Test
    fun `the owed removal also takes the abandoned connection out of Shizuku's set`() {
        val bound = slot<ServiceConnection>()
        every { Shizuku.pingBinder() } returns true
        every { Shizuku.bindUserService(any(), capture(bound)) } returns Unit
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        com.baba.callvault.data.AppPreferences(app).setPrivilegedMode(com.baba.callvault.data.PrivilegedMode.SHIZUKU)
        ShizukuBackend.attach(app)
        assertTrue(ShizukuBackend.start().ok)
        val old = bound.captured

        serverHangsOnPing()
        stopOnWorker()
        hung.countDown()
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns true
        stopOnWorker()

        verify(exactly = 1) { Shizuku.unbindUserService(any(), old, true) }
    }

    @Test
    fun `a stop from the main thread goes to a worker and does not ping on the calling thread`() {
        every { Shizuku.pingBinder() } returns true
        val queued = mutableListOf<Runnable>()
        ShizukuBackend.offMain = { queued += it }

        ShizukuBackend.stop(remove = true) // the test thread is the main thread

        assertEquals(1, queued.size)
        verify(exactly = 0) { Shizuku.pingBinder() }
        verify(exactly = 0) { Shizuku.unbindUserService(any(), any(), any()) }
    }

    @Test
    fun `requestPermission on the main thread goes to a worker`() {
        every { Shizuku.requestPermission(any()) } returns Unit
        val queued = mutableListOf<Runnable>()
        ShizukuBackend.offMain = { queued += it }

        ShizukuBackend.requestPermission()

        assertEquals(1, queued.size)
        verify(exactly = 0) { Shizuku.requestPermission(any()) }
    }

    @Test
    fun `a healthy server is unbound as before`() {
        every { Shizuku.pingBinder() } returns true
        assertTrue(stopOnWorker())
        verify(exactly = 1) { Shizuku.unbindUserService(any(), any(), true) }
    }
}
