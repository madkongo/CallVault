/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.content.Context
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.AdbShell
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Sweep M2: the ADB launcher reused a held binder on `isConnected` (= "a binder is held") alone. A recorder that died before its
 * death notice was then reported as running, and the call's first binder call failed. A dead held binder is now dropped and launched
 * over; an alive one is still reused, and an unreadable one keeps today's reuse (UNKNOWN changes nothing).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LauncherDeadReuseTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun recorder(alive: Boolean?): IRecorderService {
        val binder = mockk<IBinder>(relaxed = true) {
            if (alive == null) every { isBinderAlive } throws SecurityException("unreadable") else every { isBinderAlive } returns alive
        }
        return mockk(relaxed = true) { every { asBinder() } returns binder }
    }

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        mockkObject(RecorderServerLauncher)
        every { RecorderServerLauncher["launchWithAttempts"](any<Context>(), any<LaunchContext>(), any<String>(), any<Long>()) } returns false
        every { RecorderServerLauncher["applyWdPolicy"](any<Context>(), any<Boolean>()) } returns Unit
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        unmockkAll()
    }

    private val launch = LaunchContext(BringUpCaller.OTHER)

    private fun runLocked(): Boolean {
        val m = RecorderServerLauncher::class.java.getDeclaredMethod(
            "ensureServerRunningLocked", Context::class.java, LaunchContext::class.java, Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return m.invoke(RecorderServerLauncher, app, launch, 1_000L) as Boolean
    }

    @Test
    fun `a held binder that is dead is dropped and the run launches`() {
        RecorderConnection.onBinderReceived(recorder(alive = false))
        val up = runLocked()
        assertFalse("not reported as running", up)
        assertFalse(RecorderConnection.isConnected)
        assertTrue("this run launched", launch.launchedThisRun)
    }

    @Test
    fun `a held binder that is alive is reused, no launch`() {
        RecorderConnection.onBinderReceived(recorder(alive = true))
        assertTrue(runLocked())
        assertFalse("reused, no launch", launch.launchedThisRun)
    }

    @Test
    fun `an unreadable liveness keeps today's reuse`() {
        RecorderConnection.onBinderReceived(recorder(alive = null))
        assertTrue(runLocked())
        assertTrue(RecorderConnection.isConnected)
    }
}
