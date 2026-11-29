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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * G06-B2 r3, R2-M1: a call's STOP detaches only that call from the shared bring-up run. A non-call caller (the keep-alive) that joined
 * gets the run's own result, never a failure caused by the call's STOP. A call alone still ends as STOPPED.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedRunStopTest {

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
    fun `the keep-alive that joined a call's run gets the run's own result when the call stops`() {
        val stop = AtomicBoolean(false)
        val callResult = AtomicReference<Boolean?>(null)
        val keepAliveResult = AtomicReference<Boolean?>(null)
        val call = Thread { callResult.set(BringUpDeadline.withStop({ stop.get() }) { RecorderBackend.ensureRunning(app) }) }
            .apply { isDaemon = true; start() }
        until { LaunchProgress.lastStep.startsWith("attempt 1") }
        val keepAlive = Thread { keepAliveResult.set(RecorderBackend.ensureRunning(app)) }.apply { isDaemon = true; start() }
        until { log().contains("joined the one already running") }
        // The STOP lands in attempt 1's binder wait (after the launch command), where the stop is read.
        until { LaunchProgress.lastStep == "attempt 1: launch command sent" || LaunchProgress.lastStep == "binder poll tick" }
        stop.set(true)
        Thread.sleep(600) // the old code had ended the run within one 150 ms poll by now
        RecorderConnection.onBinderReceived(recorder())
        keepAlive.join(30_000)
        call.join(30_000)
        assertEquals("the keep-alive's result is the run's own", true, keepAliveResult.get())
        assertTrue(log().contains("the call's start ended; the run goes on for the 1 other caller(s) waiting for it"))
    }

    @Test
    fun `a call alone that stops still ends its run as STOPPED`() {
        val result = BringUpDeadline.withStop({ LaunchProgress.lastStep == "attempt 1: launch command sent" }) { RecorderBackend.ensureRunning(app) }
        assertFalse(result)
        assertTrue(log().contains("during attempt 1's wait for the binder; not launching further"))
    }

    @Test
    fun `R3-L2 - a keep-alive that joined just after the leading call read its STOP runs once more for itself`() {
        // The leader's launch is replaced: it lets the keep-alive join, then ends as the call's STOP made it end (no joiner was
        // counted when the leader read the STOP). The keep-alive's own fresh run then brings the recorder up.
        mockkObject(RecorderServerLauncher)
        val keepAliveResult = AtomicReference<Boolean?>(null)
        var launches = 0
        var keepAlive: Thread? = null
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            launches++
            val launch = secondArg<LaunchContext>()
            if (launches == 1) {
                keepAlive = Thread { keepAliveResult.set(RecorderBackend.ensureRunning(app)) }.apply { isDaemon = true; start() }
                until { log().contains("recorder bring-up: ") && log().contains("joined the one already running") }
                launch.stoppedByCall = true
                false
            } else {
                RecorderConnection.onBinderReceived(recorder())
                true
            }
        }
        val callResult = BringUpDeadline.withStop({ true }) { RecorderBackend.ensureRunning(app) }
        keepAlive!!.join(30_000)
        assertFalse("the call itself ended as stopped", callResult)
        assertEquals("the keep-alive's own run brought the recorder up", true, keepAliveResult.get())
        assertEquals(2, launches)
        assertTrue(log().contains("joined a run a call's STOP ended; starting a fresh run for it"))
    }
}
