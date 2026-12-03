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
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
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
 * ping on a worker says the server answers; a server that does not answer leaves the removal owed, and the next stop pays it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuStopHungServerTest {

    private val hung = CountDownLatch(1)

    @Before
    fun setUp() {
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
        mockkStatic(Shizuku::class)
        every { Shizuku.checkSelfPermission() } returns PackageManager.PERMISSION_GRANTED
        every { Shizuku.unbindUserService(any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        hung.countDown()
        unmockkAll()
        ShizukuBackend.resetOwedRemovalForTest()
    }

    private fun serverHangsOnPing() {
        every { Shizuku.pingBinder() } answers { hung.await(30, TimeUnit.SECONDS); false }
    }

    @Test
    fun `a stop from the switch worker returns on time and never unbinds on main while the server is hung`() {
        serverHangsOnPing()
        val returned = CountDownLatch(1)
        Thread { ShizukuBackend.stop(remove = true); returned.countDown() }.apply { isDaemon = true }.start()

        assertTrue("stop() must return although Shizuku never answers", returned.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 0) { Shizuku.unbindUserService(any(), any(), any()) }
        assertTrue("the removal is owed, not dropped", ShizukuBackend.removalOwed())
    }

    @Test
    fun `a stop on the main thread with a hung server does not call unbind either`() {
        serverHangsOnPing()
        ShizukuBackend.stop(remove = true)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 0) { Shizuku.unbindUserService(any(), any(), any()) }
    }

    @Test
    fun `the owed removal is paid by the next stop once the server answers`() {
        serverHangsOnPing()
        ShizukuBackend.stop(remove = true)
        // The server is back: the stuck ping returns and frees its slot.
        hung.countDown()
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
        every { Shizuku.pingBinder() } returns true

        ShizukuBackend.stop(remove = true)
        shadowOf(Looper.getMainLooper()).idle()

        verify(exactly = 1) { Shizuku.unbindUserService(any(), any(), true) }
        assertEquals(false, ShizukuBackend.removalOwed())
    }

    @Test
    fun `a healthy server is unbound as before`() {
        every { Shizuku.pingBinder() } returns true
        ShizukuBackend.stop(remove = true)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { Shizuku.unbindUserService(any(), any(), true) }
    }
}
