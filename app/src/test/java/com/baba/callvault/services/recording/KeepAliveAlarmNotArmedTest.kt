/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** G07-A round 2 (briefs/g07a-r2.md), L3 (r2 item 4): an alarm that cannot be armed is told. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveAlarmNotArmedTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()


    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = context.getSystemService(NotificationManager::class.java)
    private val am get() = context.getSystemService(AlarmManager::class.java)
    private val min = 60_000L

    private class Refusing(base: Context) : ContextWrapper(base) {
        override fun startForegroundService(service: Intent?): ComponentName? =
            throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")
    }

    private class NoAlarms(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = if (name == Context.ALARM_SERVICE) null else super.getSystemService(name)
    }

    @Before
    fun setUp() {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        KeepAliveStartLog.forgetForTest()
        KeepAliveBackupAlarm.forgetForTest()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setAdbPaired(true)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 3)
        context.getSharedPreferences("cv_keepalive_backup", Context.MODE_PRIVATE).edit().clear().commit()
        am.cancel(KeepAliveBackupAlarm.pendingIntent(context))
        nm.cancelAll()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() {
        KeepAliveStartLog.drainForTest()
    }

    private fun drain(): String { KeepAliveStartLog.drainForTest(); return UsbDebuggingEvents.readForReport(context).orEmpty() }
    private fun down() = shadowOf(nm).getNotification(KeepAliveDownNotice.ID)
    private fun textOf(n: android.app.Notification) = n.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString()
    private fun ours() = shadowOf(am).scheduledAlarms.filter { it.operation != null && shadowOf(it.operation).savedIntent.action == KeepAliveBackupAlarm.ACTION }
    private fun pi() = PendingIntent.getActivity(context, 1, Intent(), PendingIntent.FLAG_IMMUTABLE)
    private fun exempt(on: Boolean) = shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, on)


    @Test
    fun `an alarm that cannot be armed while the keep-alive is down posts 4741 naming it`() {
        KeepAliveBackupAlarm.arm(NoAlarms(context), KeepAliveBackupAlarm.ArmWhy.APP_START)
        val t = drain()
        assertTrue(down() != null)
        assertTrue(t, t.contains("backupAlarm=not-armed(NullPointerException)"))
    }

    @Test
    fun `a later successful arm clears the not-armed mark`() {
        KeepAliveBackupAlarm.arm(NoAlarms(context), KeepAliveBackupAlarm.ArmWhy.APP_START)
        drain()
        KeepAliveBackupAlarm.arm(context, KeepAliveBackupAlarm.ArmWhy.APP_START)
        nm.cancelAll()
        KeepAliveDownNotice.evaluateAndPost(context, KeepAliveDownNotice.Trigger.RETRY)
        assertFalse(drain().substringAfterLast("trigger=retry").contains("not-armed"))
    }

    // ---- 5. the 4733 race ----

    @Test
    fun `an unarmed alarm right after an accepted start is only logged, never a false could-not-be-started`() {
        KeepAliveBackupAlarm.onDelivered(NoAlarms(context)) // the start is accepted; the re-arm then fails
        val t = drain()
        assertTrue(t, t.contains("backup alarm: keep-alive was down, started"))
        assertNull("no 4741 after an accepted start", down())
        assertTrue(t, t.contains("backup alarm: not armed, not told now: a start was just accepted"))
    }

    @Test
    fun `an unarmed alarm while the keep-alive runs is only logged`() {
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java)).create()
        try {
            KeepAliveBackupAlarm.arm(NoAlarms(context), KeepAliveBackupAlarm.ArmWhy.TICK)
            val t = drain()
            assertNull(down())
            assertTrue(t, t.contains("backup alarm: not armed, not told now: the keep-alive is running"))
        } finally {
            controller.destroy()
        }
    }
}
