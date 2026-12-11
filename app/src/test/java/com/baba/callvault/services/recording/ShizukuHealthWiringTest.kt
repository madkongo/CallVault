/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.server.ShizukuBind
import com.baba.callvault.server.ShizukuRecorderHealth
import com.baba.callvault.server.ShizukuStart
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.server.ShizukuStatusCache
import com.baba.callvault.testing.IsolatedWorkManagerRule
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G07-B §3.2 through the real wiring: the Shizuku bring-up's outcome, the keep-alive's connect and death hooks and its Shizuku
 * relaunch feed [ShizukuRecorderHealth], [ShizukuStatusCache] and the Shizuku streak, in the order production runs them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuHealthWiringTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        com.baba.callvault.server.ShizukuStatusRead.forgetForTest() // the status cache must not carry the last test's answer
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        clean()
    }

    @After
    fun tearDown() {
        unmockkAll()
        com.baba.callvault.server.ShizukuStatusRead.forgetForTest()
        clean()
        KeepAliveStartLog.drainForTest()
    }

    private fun clean() {
        RecorderDownState.alerted = false
        ShizukuRecorderHealth.reset()
        ShizukuStatusCache.resetForTest()
        ShizukuDownDiagnosis.resetForTest()
        DaemonKeepAliveService.stuckRecovery.reset()
        DaemonKeepAliveService.shizukuRecovery.reset()
    }

    @Test
    fun `a Shizuku bring-up that starts no recorder is counted`() {
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuBackend.hasPermission() } returns true
        every { ShizukuBackend.isInstalled(any()) } returns true
        every { ShizukuBackend.start() } returns ShizukuStart.Refused

        assertFalse(RecorderBackend.ensureRunning(context))

        assertEquals(1, ShizukuRecorderHealth.counts().bindTimeouts)
    }

    @Test
    fun `the keep-alive counts a quick death after a connect, and its failed Shizuku relaunch feeds only the Shizuku streak`() {
        mockkObject(RecorderBackend)
        com.baba.callvault.server.ShizukuStatusRead.reader = { ShizukuStatus.READY }
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns false
        DaemonKeepAliveService.shizukuRecovery.onAttemptFailed() // one failure before: the relaunch's failure makes it stuck
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java))
        try {
            controller.create().startCommand(0, 1)
            shadowOf(Looper.getMainLooper()).idle()

            RecorderConnection.onConnected!!.invoke()
            RecorderConnection.onDeath!!.invoke()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, ShizukuRecorderHealth.counts().deathsAfterBind)
            assertEquals(ShizukuStatus.READY, ShizukuStatusCache.fresh(android.os.SystemClock.elapsedRealtime()))
            val deadline = System.nanoTime() + 20_000_000_000L
            while (!DaemonKeepAliveService.shizukuRecovery.isStuck && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue("the failed Shizuku relaunch must count on the Shizuku streak", DaemonKeepAliveService.shizukuRecovery.isStuck)
            assertFalse(DaemonKeepAliveService.stuckRecovery.isStuck)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `a Shizuku bind that left a recording host of another version alone is not a failed recovery attempt`() {
        mockkObject(RecorderBackend)
        com.baba.callvault.server.ShizukuStatusRead.reader = { ShizukuStatus.READY }
        val asked = java.util.concurrent.CountDownLatch(1)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } answers { asked.countDown(); false }
        every { RecorderBackend.lastShizukuBind } returns ShizukuBind.SparedRecordingHost
        DaemonKeepAliveService.shizukuRecovery.onAttemptFailed() // one failure before: a second one WOULD make it stuck
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java))
        try {
            controller.create().startCommand(0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            RecorderConnection.onConnected!!.invoke()
            RecorderConnection.onDeath!!.invoke()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue("the keep-alive asked for the recorder", asked.await(20, java.util.concurrent.TimeUnit.SECONDS))
            val until = System.nanoTime() + 3_000_000_000L
            while (!DaemonKeepAliveService.shizukuRecovery.isStuck && System.nanoTime() < until) Thread.sleep(20)
            assertFalse("a spared host is recording the call: recovery is not stuck", DaemonKeepAliveService.shizukuRecovery.isStuck)
        } finally {
            controller.destroy()
        }
    }
}
