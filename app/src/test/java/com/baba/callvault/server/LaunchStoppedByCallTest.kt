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
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G06-B2 r2, general M1: a STOP during the launcher's waits is STOPPED, never "no binder". The run launches nothing more: no next
 * attempt (each reconnects, relaunches and clears), no launch after a stopped hand-over wait (BabApps item 115). One line says so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LaunchStoppedByCallTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        LaunchProgress.stamp("test setup") // process-wide: no step left over from another test
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        every { AdbShell.ensureConnected(any()) } returns true
        every { AdbShell.forceReconnect(any()) } returns true
        every { AdbShell.waitForShellReady(any(), any()) } returns true
        every { AdbShell.openShell(any(), any()) } throws IllegalStateException("no shell in this test")
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        unmockkAll()
    }

    private fun locked(launch: LaunchContext): Boolean {
        val m = RecorderServerLauncher::class.java.getDeclaredMethod(
            "ensureServerRunningLocked", Context::class.java, LaunchContext::class.java, Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return m.invoke(RecorderServerLauncher, app, launch, 3_000L) as Boolean
    }

    @Test
    fun `a call already stopped at the hand-over wait launches nothing`() {
        val launch = LaunchContext(BringUpCaller.OTHER)
        val up = BringUpDeadline.withStop({ true }) { locked(launch) }
        assertFalse(up)
        assertFalse("no launch after a stopped hand-over wait", launch.launchedThisRun)
        assertTrue(launch.stoppedByCall)
        assertTrue(UsbDebuggingEvents.readForReport(app).orEmpty().contains("the call's start ended while waiting for a running recorder's hand-over"))
    }

    @Test
    fun `a STOP during attempt 1's binder wait runs no attempt 2`() {
        val launch = LaunchContext(BringUpCaller.OTHER)
        val stop = { LaunchProgress.lastStep == "attempt 1: launch command sent" }
        val up = BringUpDeadline.withStop(stop) { locked(launch) }
        assertFalse(up)
        assertTrue(launch.stoppedByCall)
        verify(exactly = 0) { AdbShell.forceReconnect(any()) }
        assertTrue(UsbDebuggingEvents.readForReport(app).orEmpty().contains("during attempt 1's wait for the binder; not launching further"))
    }
}
