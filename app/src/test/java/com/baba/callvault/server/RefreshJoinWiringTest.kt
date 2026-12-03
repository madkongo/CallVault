/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * rf/g04-e2 round 2, general M1: a call that joins a relaunch the pairing hop is leading must still get its own bring-up. The hop's relaunch ends
 * its wait for the heavy lock because the call arrived (that is its stop); the run's result is "not connected" and it is not the call's STOP,
 * so the call used to take that result and drop to the late-start path. Now the call runs once more for itself, as a non-call joiner does after a
 * call's STOP (R3-L2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RefreshJoinWiringTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun recorder(): IRecorderService {
        val b = mockk<IBinder>(relaxed = true) { every { isBinderAlive } returns true }
        return mockk(relaxed = true) { every { asBinder() } returns b; every { diagnosticDump(any(), any()) } returns "" }
    }

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        LaunchProgress.stamp("test setup")
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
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

    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    private fun until(what: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!what() && System.nanoTime() < deadline) Thread.sleep(20)
    }

    @Test
    fun aCallThatJoinedTheHopsRelaunchRunsOnceMoreForItself() {
        mockkObject(RecorderServerLauncher)
        val callResult = AtomicReference<Boolean?>(null)
        var launches = 0
        var call: Thread? = null
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            launches++
            val launch = secondArg<LaunchContext>()
            if (launches == 1) {
                // The hop leads. A ring's bring-up joins; the hop's own stop (the call arrived) ends its wait for the heavy lock.
                call = Thread { callResult.set(BringUpDeadline.withStop({ false }) { RecorderBackend.ensureRunning(app) }) }.apply { isDaemon = true; start() }
                until { log().contains("joined the one already running") }
                launch.stoppedByRefresh = true
                false
            } else {
                RecorderConnection.onBinderReceived(recorder())
                true
            }
        }
        val hopResult = RecorderBackend.ensureRunning(app)
        call!!.join(30_000)
        assertEquals("the hop's own relaunch ended without a binder", false, hopResult)
        assertEquals("the call got a bring-up of its own", true, callResult.get())
        assertEquals(2, launches)
        assertTrue(log().contains("joined a run the pairing refresh ended"))
    }

    @Test
    fun aRunTheCallItselfStoppedIsStillNotRerunForTheCall() {
        mockkObject(RecorderServerLauncher)
        var launches = 0
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            launches++
            secondArg<LaunchContext>().stoppedByCall = true
            false
        }
        val result = BringUpDeadline.withStop({ true }) { RecorderBackend.ensureRunning(app) }
        assertEquals(false, result)
        assertEquals("a call's own STOP is its answer: one run", 1, launches)
    }
}
