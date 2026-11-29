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
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G06-A (BabApps #436, review M5): every standalone bring-up run has its own [LaunchContext]; no run reads or overwrites
 * another run's caller, "launched" mark or spared-daemon mark. Driven through the real [RecorderBackend.ensureRunning].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LaunchContextTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val seen = CopyOnWriteArrayList<LaunchContext>()

    private fun fakeRecorder(): IRecorderService {
        val binder: IBinder = mockk(relaxed = true) { every { isBinderAlive } returns true }
        return mockk(relaxed = true) { every { asBinder() } returns binder }
    }

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        mockkObject(AdbShell)
        every { AdbShell.releaseWirelessDebugging(any(), any()) } just runs
        mockkObject(RecorderServerLauncher)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        unmockkAll()
    }

    @Test
    fun `two runs never share a context, and the second starts clean after the first marked itself`() {
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            val launch = secondArg<LaunchContext>()
            seen += launch
            assertFalse("a fresh run has not launched yet", launch.launchedThisRun)
            assertFalse("a fresh run has spared nothing yet", launch.sparedDaemon)
            launch.launchedThisRun = true
            launch.sparedDaemon = true
            false
        }

        RecorderBackend.ensureRunning(app)
        RecorderBackend.ensureRunning(app)

        assertEquals(2, seen.size)
        assertNotSame(seen[0], seen[1])
    }

    @Test
    fun `the spared mark read by the call is the last completed run's, and a run in flight does not reset it`() {
        val secondEntered = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        var calls = 0
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            val launch = secondArg<LaunchContext>()
            if (++calls == 1) {
                // Run 1 leaves a recording daemon alone, and its binder has not come back.
                launch.launchedThisRun = true
                launch.sparedDaemon = true
            } else {
                secondEntered.countDown()
                releaseSecond.await(5, TimeUnit.SECONDS)
            }
            false
        }

        assertFalse(RecorderBackend.ensureRunning(app))
        assertTrue("run 1 spared a recording daemon", RecorderBackend.recordingDaemonSpared(app))

        val pool = Executors.newSingleThreadExecutor()
        try {
            val second = pool.submit<Boolean> { RecorderBackend.ensureRunning(app) }
            assertTrue(secondEntered.await(5, TimeUnit.SECONDS))
            assertTrue(
                "a keep-alive run in flight must not make the call think no daemon was spared (two captures)",
                RecorderBackend.recordingDaemonSpared(app),
            )
            releaseSecond.countDown()
            assertFalse(second.get(5, TimeUnit.SECONDS))
            assertFalse("run 2 completed and spared nothing", RecorderBackend.recordingDaemonSpared(app))
        } finally {
            releaseSecond.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `a run that launched asks for the process list before clearing leftovers, one that found the recorder up does not`() {
        val recorder = fakeRecorder()
        var launch = true
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            secondArg<LaunchContext>().launchedThisRun = launch
            RecorderConnection.onBinderReceived(recorder)
            true
        }

        assertTrue(RecorderBackend.ensureRunning(app))
        io.mockk.verify(exactly = 1) { recorder.diagnosticDump("processes_times", null) }
        launch = false
        assertTrue(RecorderBackend.ensureRunning(app))
        io.mockk.verify(exactly = 1) { recorder.diagnosticDump("processes_times", null) }
    }

    @Test
    fun `switching to Shizuku clears the spared mark`() {
        every { RecorderServerLauncher.ensureServerRunning(any(), any(), any()) } answers {
            secondArg<LaunchContext>().sparedDaemon = true
            false
        }
        RecorderBackend.ensureRunning(app)
        assertTrue(RecorderBackend.recordingDaemonSpared(app))
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.isRunning() } returns false
        every { ShizukuBackend.hasPermission() } returns false
        every { ShizukuBackend.isInstalled(any()) } returns true
        RecorderBackend.ensureRunning(app)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        assertFalse(RecorderBackend.recordingDaemonSpared(app))
    }
}
