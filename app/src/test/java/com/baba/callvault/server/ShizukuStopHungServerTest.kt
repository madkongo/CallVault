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
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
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
        // A test that bound must not leave its binding to the next one (the backend is a process-wide object).
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns true
        stopOnWorker(remove = false)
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
    fun `a removal owed is paid and said when the server answers and a fresh bind replaces the service`() {
        every { Shizuku.bindUserService(any(), any()) } returns Unit
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        com.baba.callvault.data.AppPreferences(app).setPrivilegedMode(com.baba.callvault.data.PrivilegedMode.SHIZUKU)
        ShizukuBackend.attach(app)
        serverHangsOnPing()
        stopOnWorker()
        assertTrue(ShizukuBackend.removalOwed())
        hung.countDown()
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns true

        assertTrue(ShizukuBackend.start().ok)

        assertFalse("a fresh bind settles the debt", ShizukuBackend.removalOwed())
        verify(exactly = 1) { SetupLog.i(any(), match { l -> l.render() == SafeLine.of(SetupLines.SB_OWED_PAID_BY_BIND).render() }, any()) }
    }

    @Test
    fun `a debt dropped because the server is gone for good is said, not silent`() {
        serverHangsOnPing()
        stopOnWorker()
        hung.countDown()
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns false

        stopOnWorker()

        assertFalse(ShizukuBackend.removalOwed())
        verify(exactly = 1) { SetupLog.i(any(), match { l -> l.render() == SafeLine.of(SetupLines.SB_OWED_DROPPED_DEAD).render() }, any()) }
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

    private fun bindMocks(): MutableList<ServiceConnection> {
        val bound = mutableListOf<ServiceConnection>()
        every { Shizuku.bindUserService(any(), capture(bound)) } returns Unit
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        com.baba.callvault.data.AppPreferences(app).setPrivilegedMode(com.baba.callvault.data.PrivilegedMode.SHIZUKU)
        ShizukuBackend.attach(app)
        return bound
    }

    @Test
    fun `a start is not refused because a stop's ping is still hung`() {
        val bound = bindMocks()
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        every { Shizuku.pingBinder() } answers {
            if (first.getAndSet(false)) { while (hung.count > 0) { try { hung.await(30, TimeUnit.SECONDS) } catch (_: InterruptedException) { } } }
            true
        }
        stopOnWorker() // its ping is hung and stays pinned past the cap
        assertTrue(BoundedCall.isRunning(BoundedName.SHIZUKU_PING))

        val started = ShizukuBackend.start()

        assertTrue("the server answers: the start must not be Refused by the stop's pinned ping", started.ok)
        assertEquals(1, bound.size)
    }

    @Test
    fun `a second hung stop keeps the first abandoned connection too`() {
        val bound = bindMocks()
        every { Shizuku.pingBinder() } returns true
        assertTrue(ShizukuBackend.start().ok)
        serverHangsOnPing()
        stopOnWorker() // abandons bound[0]
        hung.countDown()
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns true
        assertTrue(ShizukuBackend.start().ok) // bound[1]; a bind clears the owed flag
        val hung2 = CountDownLatch(1)
        every { Shizuku.pingBinder() } answers {
            while (hung2.count > 0) { try { hung2.await(30, TimeUnit.SECONDS) } catch (_: InterruptedException) { } }
            false
        }
        stopOnWorker() // abandons bound[1]
        hung2.countDown()
        BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns true

        stopOnWorker()

        verify(exactly = 1) { Shizuku.unbindUserService(any(), bound[0], true) }
        verify(exactly = 1) { Shizuku.unbindUserService(any(), bound[1], true) }
    }

    @Test
    fun `a stop racing a bind does not remove the new binding's service`() {
        val bound = bindMocks()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        every { Shizuku.pingBinder() } answers {
            if (first.getAndSet(false)) { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
            true
        }
        val done = CountDownLatch(1)
        Thread { ShizukuBackend.stop(true); done.countDown() }.apply { isDaemon = true }.start()
        assertTrue(entered.await(10, TimeUnit.SECONDS))

        assertTrue(ShizukuBackend.start().ok) // a new binding begins while the stop's ping is out
        release.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, bound.size)
        verify(exactly = 0) { Shizuku.unbindUserService(any(), any(), any()) }
    }
}
