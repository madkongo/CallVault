/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BabApps #421 round 2: the start from Application.onCreate is always attempted (Android also allows starts nothing here
 * can see); a refusal is caught, logged once with the real exemption state, and only then is a retry queued.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveAppStartGateTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()

    /** A context whose foreground start Android refuses, as it does for a cached process. */
    private class Refusing(base: Context) : android.content.ContextWrapper(base) {
        var attempts = 0
        override fun startForegroundService(service: android.content.Intent?): android.content.ComponentName? {
            attempts++
            throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")
        }
    }

    @Before
    fun setUp() {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        KeepAliveStartLog.forgetForTest()
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        shadowOf(app).clearStartedServices()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    private fun events(): String { KeepAliveStartLog.drainForTest(); return UsbDebuggingEvents.readForReport(context).orEmpty() }

    private fun retryStates(): List<WorkInfo.State> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork("keep-alive-retry").get().map { it.state }

    @Test
    fun `the start is attempted at app start whatever the process looks like`() {
        DaemonKeepAliveService.startAtAppStart(context)
        assertNotNull(shadowOf(app).nextStartedService)
        assertEquals(emptyList<WorkInfo.State>(), retryStates())
    }

    @Test
    fun `a refusal is logged with the real exemption state and then queues the retry`() {
        val refusing = Refusing(context)
        DaemonKeepAliveService.startAtAppStart(refusing)
        assertEquals(1, refusing.attempts)
        val line = events()
        assertTrue(line, line.contains("keep-alive start refused: IllegalStateException"))
        assertTrue(line, Regex("batteryExempt=(true|false)").containsMatchIn(line))
        assertTrue("always-on timeline line", line.contains("event: "))
        assertEquals(listOf(WorkInfo.State.ENQUEUED), retryStates())
    }

    @Test
    fun `an unreadable exemption is said to be unknown, not false`() {
        KeepAliveStartLog.refused(context, IllegalStateException("x"), null)
        assertTrue(events().contains("batteryExempt=unknown"))
    }

    @Test
    fun `the refusal line is thinned`() {
        val refusing = Refusing(context)
        repeat(5) { DaemonKeepAliveService.startAtAppStart(refusing) }
        assertEquals(1, Regex("keep-alive start refused").findAll(events()).count())
    }

    @Test
    fun `a refusal line left by a process that died is written at the next start`() {
        context.getSharedPreferences("cv_keepalive_start_log", Context.MODE_PRIVATE).edit()
            .putString("pending_line", "keep-alive start refused: IllegalStateException: x batteryExempt=false").putInt("pending_pid", -42).commit()
        DaemonKeepAliveService.startAtAppStart(context)
        val line = events()
        assertTrue(line, line.contains("written late"))
        assertTrue(context.getSharedPreferences("cv_keepalive_start_log", Context.MODE_PRIVATE).getString("pending_line", null) == null)
    }

    @Test
    fun `a late line names the Android 12 refusal class a dead process stored`() {
        val prefs = context.getSharedPreferences("cv_keepalive_start_log", Context.MODE_PRIVATE)
        prefs.edit().putString("pending_line", "x").putString("pending_class", "android.app.ForegroundServiceStartNotAllowedException")
            .putString("pending_exempt", "false").putInt("pending_pid", -42).commit()
        DaemonKeepAliveService.startAtAppStart(context)
        val line = events()
        assertTrue(line, line.contains("keep-alive start refused: ForegroundServiceStartNotAllowedException batteryExempt=false (written late"))
    }

    @Test
    fun `a late line does not print a foreign class that shares a listed simple name`() {
        val prefs = context.getSharedPreferences("cv_keepalive_start_log", Context.MODE_PRIVATE)
        prefs.edit().putString("pending_line", "x").putString("pending_class", "com.vendor.secret.IllegalStateException")
            .putString("pending_exempt", "false").putInt("pending_pid", -42).commit()
        DaemonKeepAliveService.startAtAppStart(context)
        val line = events()
        assertTrue(line, line.contains("keep-alive start refused: unrecognised batteryExempt=false (written late"))
    }

    @Test
    fun `a written refusal line leaves no marker behind`() {
        KeepAliveStartLog.refused(context, IllegalStateException("x"), false)
        events()
        assertTrue(context.getSharedPreferences("cv_keepalive_start_log", Context.MODE_PRIVATE).getString("pending_line", null) == null)
    }

    @Test
    fun `an app-start refusal is written once, not again as a dead process's leftover`() {
        DaemonKeepAliveService.startAtAppStart(Refusing(context))
        assertEquals(1, Regex("keep-alive start refused").findAll(events()).count())
        assertTrue(!events().contains("written late"))
    }
}
