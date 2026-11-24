/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BabApps #421: Application.onCreate used to call startForegroundService at EVERY process start, and a process woken
 * for a broadcast or job is "cached empty", so Android 12+ refused it (ForegroundServiceStartNotAllowedException)
 * ~100 ms before the receiver's own exempt start succeeded. The start from onCreate now happens only where it is
 * allowed; everything below runs the real [DaemonKeepAliveService.startAtAppStart] with the two probes replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveAppStartGateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        KeepAliveStartLog.forgetForTest()
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        shadowOf(app).clearStartedServices()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    private fun events(): String = UsbDebuggingEvents.readForReport(context).orEmpty()

    private fun retryStates(): List<WorkInfo.State> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork("keep-alive-retry").get().map { it.state }

    @Test
    fun `a cached process without the battery exemption does not start the service from onCreate`() {
        DaemonKeepAliveService.startAtAppStart(
            context, importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED, batteryExempt = false,
        )
        assertNull("no foreground start may be attempted", shadowOf(app).nextStartedService)
        val line = events()
        assertTrue(line, line.contains("left to the starting component"))
        assertTrue(line, line.contains("batteryExempt=false"))
        assertTrue("always-on timeline line", line.contains("event: "))
    }

    @Test
    fun `the skip still leaves a retry for a process no exempt component starts`() {
        DaemonKeepAliveService.startAtAppStart(
            context, importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED, batteryExempt = false,
        )
        assertEquals(listOf(WorkInfo.State.ENQUEUED), retryStates())
    }

    @Test
    fun `the battery exemption allows the start`() {
        DaemonKeepAliveService.startAtAppStart(
            context, importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED, batteryExempt = true,
        )
        assertNotNull(shadowOf(app).nextStartedService)
        assertEquals(emptyList<WorkInfo.State>(), retryStates())
    }

    @Test
    fun `a foreground process starts the service without the exemption`() {
        DaemonKeepAliveService.startAtAppStart(
            context, importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND, batteryExempt = false,
        )
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `an unreadable exemption still tries the start`() {
        DaemonKeepAliveService.startAtAppStart(
            context, importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED, batteryExempt = null,
        )
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `the skip line is thinned`() {
        repeat(5) {
            DaemonKeepAliveService.startAtAppStart(
                context, importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED, batteryExempt = false,
            )
        }
        assertEquals(1, Regex("left to the starting component").findAll(events()).count())
    }

    @Test
    fun `gate decisions`() {
        val cached = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        val top = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        assertFalse(KeepAliveAppStartGate.mayStart(cached, false))
        assertTrue(KeepAliveAppStartGate.mayStart(cached, true))
        assertTrue(KeepAliveAppStartGate.mayStart(top, false))
        assertTrue(KeepAliveAppStartGate.mayStart(null, null))
    }
}
