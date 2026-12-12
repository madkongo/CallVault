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
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.recording.KeepAliveBackupAlarm.State
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.shadows.ShadowAlarmManager

/**
 * #362 (design §2.3, H3, M6, N-M4): the backup alarm outside the keep-alive. A non-wakeup ELAPSED_REALTIME inexact alarm,
 * re-armed by elapsed time from the tick, armed at every app start / refusal / give-up without ever shortening a pending
 * back-off, cancelled only by stop(), and its delivery table. Runs per day are a fake-clock property of [KeepAliveBackupAlarm]
 * plus the alarm type; the real counts are the coordinator's emulator run E3b.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveBackupAlarmTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val am get() = context.getSystemService(AlarmManager::class.java)
    private val nm get() = context.getSystemService(NotificationManager::class.java)
    private val min = 60_000L

    private class Refusing(base: Context) : ContextWrapper(base) {
        override fun startForegroundService(service: Intent?): ComponentName? =
            throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")
    }

    /** A context with no AlarmManager: `set` throws inside the arm. */
    private class NoAlarms(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = if (name == Context.ALARM_SERVICE) null else super.getSystemService(name)
    }

    @Before
    fun setUp() {
        // A stop() sent in an earlier test is never delivered by Robolectric; in the app it always is (#531).
        KeepAliveStop.resetForTest()
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        KeepAliveStartLog.forgetForTest()
        KeepAliveBackupAlarm.forgetForTest()
        BoundedCall.forgetForTest()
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
    fun tearDown() { KeepAliveStartLog.drainForTest() }

    private fun drain(): String { KeepAliveStartLog.drainForTest(); return UsbDebuggingEvents.readForReport(context).orEmpty() }
    private fun ours(): List<ShadowAlarmManager.ScheduledAlarm> =
        shadowOf(am).scheduledAlarms.filter { it.operation != null && shadowOf(it.operation).savedIntent.action == KeepAliveBackupAlarm.ACTION }
    private fun stored(): State? = KeepAliveBackupAlarm.read(context).getOrNull()

    // ---- the plan (fake clock, pure) ----

    private val k = "b=false;o=false"
    private val t0 = 10_000_000L

    @Test
    fun `nothing stored arms in 20 min at step 0`() {
        assertEquals(State(t0 + 20 * min, 0, 3, k, t0), KeepAliveBackupAlarm.planArm(null, t0, 3, k))
    }

    @Test
    fun `a process start while a 3 h back-off is pending keeps the 3 h time`() {
        val pending = State(t0 + 170 * min, 2, 3, k, t0 - 10 * min)
        val planned = KeepAliveBackupAlarm.planArm(pending, t0, 3, k)
        assertEquals(t0 + 170 * min, planned.nextAtElapsed)
        assertEquals(2, planned.step)
    }

    @Test
    fun `a new boot or a new exemption state resets to 20 min`() {
        val pending = State(t0 + 170 * min, 2, 3, k, t0)
        assertEquals(State(t0 + 20 * min, 0, 4, k, t0), KeepAliveBackupAlarm.planArm(pending, t0, 4, k))
        assertEquals(State(t0 + 20 * min, 0, 3, "b=true;o=false", t0), KeepAliveBackupAlarm.planArm(pending, t0, 3, "b=true;o=false"))
    }

    @Test
    fun `an expired entry of the same spell arms in 20 min and keeps its step`() {
        val expired = State(t0 - min, 2, 3, k, t0 - 200 * min)
        assertEquals(State(t0 + 20 * min, 2, 3, k, t0), KeepAliveBackupAlarm.planArm(expired, t0, 3, k))
    }

    @Test
    fun `a pending time beyond the longest step is not trusted`() {
        val stale = State(t0 + 7 * 60 * min, 1, -1, k, 0L) // an unreadable boot count: elapsed time from another boot
        assertEquals(t0 + 20 * min, KeepAliveBackupAlarm.planArm(stale, t0, -1, k).nextAtElapsed)
    }

    @Test
    fun `the back-off after refusals is 20 min, 1 h, 3 h, then 6 h`() {
        var s: State? = null
        val delays = (1..5).map { val next = KeepAliveBackupAlarm.planRefused(s, t0, 3, k); s = next; next.nextAtElapsed - t0 }
        assertEquals(listOf(60 * min, 180 * min, 360 * min, 360 * min, 360 * min), delays)
        assertEquals(20 * min, KeepAliveBackupAlarm.planArm(null, t0, 3, k).nextAtElapsed - t0)
    }

    @Test
    fun `a refusal after an exemption change starts the back-off again`() {
        val high = State(t0, 3, 3, k, t0)
        assertEquals(1, KeepAliveBackupAlarm.planRefused(high, t0, 3, "b=false;o=true").step)
    }

    @Test
    fun `the tick re-arms by elapsed time, once per 15 min, a sleep included`() {
        assertTrue(KeepAliveBackupAlarm.tickShouldRearm(Long.MIN_VALUE, t0))
        assertFalse(KeepAliveBackupAlarm.tickShouldRearm(t0, t0 + 14 * min))
        assertTrue(KeepAliveBackupAlarm.tickShouldRearm(t0, t0 + 15 * min))
        // A fake clock advancing 30 min of elapsed time across one tick (a sleep): exactly one re-arm.
        var last = t0
        var rearms = 0
        for (now in listOf(t0 + min, t0 + 2 * min, t0 + 32 * min, t0 + 33 * min)) {
            if (KeepAliveBackupAlarm.tickShouldRearm(last, now)) { rearms++; last = now }
        }
        assertEquals(1, rearms)
    }

    @Test
    fun `a day of healthy ticks costs at most 96 re-arms`() {
        var last = Long.MIN_VALUE
        var rearms = 0
        var now = t0
        while (now < t0 + 24 * 60 * min) { if (KeepAliveBackupAlarm.tickShouldRearm(last, now)) { rearms++; last = now }; now += min }
        assertEquals(96, rearms)
    }

    // ---- the alarm itself ----

    @Test
    fun `the alarm is a non-wakeup elapsed-time inexact alarm to the not-exported receiver`() {
        KeepAliveBackupAlarm.armAsync(context, KeepAliveBackupAlarm.ArmWhy.APP_START)
        drain()
        val alarm = ours().single()
        assertEquals("ELAPSED_REALTIME, not _WAKEUP", AlarmManager.ELAPSED_REALTIME, alarm.type)
        assertFalse(alarm.isAllowWhileIdle)
        assertNull(alarm.alarmClockInfo)
        assertEquals(SystemClock.elapsedRealtime() + 20 * min, alarm.triggerAtTime)
        assertEquals(KeepAliveBackupReceiver::class.java.name, shadowOf(alarm.operation).savedIntent.component?.className)
        val info = context.packageManager.getReceiverInfo(ComponentName(context, KeepAliveBackupReceiver::class.java), 0)
        assertFalse("not exported", info.exported)
    }

    @Test
    fun `no exact-alarm permission is declared`() {
        val perms = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toList()
        assertFalse(perms.contains("android.permission.SCHEDULE_EXACT_ALARM"))
        assertFalse(perms.contains("android.permission.USE_EXACT_ALARM"))
    }

    @Test
    fun `an arm that throws is one line and never a crash`() {
        KeepAliveBackupAlarm.arm(NoAlarms(context), KeepAliveBackupAlarm.ArmWhy.APP_START)
        assertTrue(drain().contains("backup alarm: could not arm (app start): NullPointerException"))
    }

    // ---- where it is armed (M6) ----

    @Test
    fun `a refused app start arms the alarm`() {
        DaemonKeepAliveService.startAtAppStart(Refusing(context))
        drain()
        assertEquals(1, ours().size)
    }

    @Test
    fun `an app start with recording stopped arms nothing`() {
        AppPreferences(context).setRecordingState(RecordingState.STOPPED)
        DaemonKeepAliveService.startAtAppStart(context)
        drain()
        assertEquals(0, ours().size)
    }

    @Test
    fun `the retry give-up arms the alarm`() {
        KeepAliveRetry.schedule(context, KeepAliveRetry.MAX_ATTEMPTS + 1, KeepAliveRetry.Why.START_REFUSED_AGAIN)
        drain()
        assertEquals(1, ours().size)
    }

    @Test
    fun `the running keep-alive's tick arms it, onDestroy leaves it, stop cancels it`() {
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java))
        try {
            controller.create().startCommand(0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            drain()
            assertEquals(1, ours().size)
        } finally {
            controller.destroy()
        }
        drain()
        assertEquals("onDestroy never cancels it", 1, ours().size)
        DaemonKeepAliveService.stop(context)
        drain()
        assertEquals(0, ours().size)
        assertNull(stored())
    }

    // ---- the delivery table ----

    @Test
    fun `delivery while the keep-alive runs re-arms 20 min with one line a day at most`() {
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java)).create()
        try {
            KeepAliveBackupAlarm.onDelivered(context)
            KeepAliveBackupAlarm.onDelivered(context)
            val t = drain()
            assertEquals(1, Regex("backup alarm: keep-alive alive").findAll(t).count())
            assertEquals(0, stored()!!.step)
            assertEquals(SystemClock.elapsedRealtime() + 20 * min, ours().single().triggerAtTime)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `delivery with recording stopped does nothing and is not re-armed`() {
        KeepAliveBackupAlarm.arm(context, KeepAliveBackupAlarm.ArmWhy.APP_START)
        am.cancel(KeepAliveBackupAlarm.pendingIntent(context)) // the alarm fired: it is no longer scheduled
        AppPreferences(context).setRecordingState(RecordingState.STOPPED)
        KeepAliveBackupAlarm.onDelivered(context)
        val t = drain()
        assertEquals(0, ours().size)
        assertTrue(t, t.contains("backup alarm: keep-alive down, recording is stopped by the user"))
    }

    @Test
    fun `delivery before setup is finished does nothing and is not re-armed`() {
        AppPreferences(context).setAdbPaired(false)
        KeepAliveBackupAlarm.onDelivered(context)
        assertEquals(0, ours().size)
        assertNull(shadowOf(nm).getNotification(KeepAliveDownNotice.ID))
    }

    @Test
    fun `a refused delivery posts 4741 and backs off to 1 h, then 3 h`() {
        KeepAliveBackupAlarm.onDelivered(Refusing(context))
        var t = drain()
        assertNotNull(shadowOf(nm).getNotification(KeepAliveDownNotice.ID))
        assertTrue(t, t.contains("backup alarm: keep-alive down, start refused (exempt=false, step=1, next in 60 min)"))
        assertEquals(SystemClock.elapsedRealtime() + 60 * min, ours().single().triggerAtTime)
        KeepAliveBackupAlarm.onDelivered(Refusing(context))
        t = drain()
        assertTrue(t, t.contains("step=2, next in 180 min"))
        // A process start (the cold start this delivery caused) keeps the pending 3 h time.
        KeepAliveBackupAlarm.arm(context, KeepAliveBackupAlarm.ArmWhy.APP_START)
        assertEquals(SystemClock.elapsedRealtime() + 180 * min, ours().single().triggerAtTime)
        assertEquals(2, stored()!!.step)
    }

    @Test
    fun `granting the exemption resets the back-off at the next arm`() {
        KeepAliveBackupAlarm.onDelivered(Refusing(context))
        drain()
        shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, true)
        KeepAliveBackupAlarm.arm(context, KeepAliveBackupAlarm.ArmWhy.APP_START)
        assertEquals(0, stored()!!.step)
        assertEquals(SystemClock.elapsedRealtime() + 20 * min, ours().single().triggerAtTime)
    }

    @Test
    fun `an accepted delivery starts the keep-alive and says so`() {
        KeepAliveBackupAlarm.onDelivered(Refusing(context))
        drain()
        assertEquals(1, stored()!!.step)
        KeepAliveBackupAlarm.onDelivered(context)
        val t = drain()
        assertTrue(t, t.contains("backup alarm: keep-alive was down, started (exempt=false)"))
        assertTrue(t, t.contains("allowed by other_system_allowance"))
        // r2 (Kotlin LOW 3): the step resets only once onStartCommand reached the foreground, not on acceptance.
        assertEquals(1, stored()!!.step)
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `a successful keep-alive start ends a back-off in progress`() {
        KeepAliveBackupAlarm.onDelivered(Refusing(context))
        drain()
        assertEquals(1, stored()!!.step)
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java))
        try {
            controller.create().startCommand(0, 1)
            drain()
            assertEquals(0, stored()!!.step)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `the broadcast runs the delivery off the main thread`() {
        val seen = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
        val check = BackupCheck { seen.set(Thread.currentThread()) }
        KeepAliveBackupAlarm.onDelivered(Refusing(context), listOf(check))
        drain()
        assertNotNull(seen.get())
        assertFalse(seen.get() == Looper.getMainLooper().thread)
        // And the real receiver, through a real broadcast and goAsync, reaches the worker.
        context.sendBroadcast(Intent(context, KeepAliveBackupReceiver::class.java).setAction(KeepAliveBackupAlarm.ACTION))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(drain().contains("backup alarm: keep-alive was down, started"))
    }

    // ---- the G08 hook ----

    @Test
    fun `the backup check list holds the risk-notice check and the start-up window judgement`() {
        // BabApps #538 added the second: a start-up window that ran out while no process was up still tells (StartupNoticesTest).
        assertEquals(2, BackupChecks.checks.size)
    }

    @Test
    fun `the risk-notice check rides the alarm and says backup`() {
        context.getSharedPreferences("cv_risk_notice", 0).edit().clear().commit()
        com.baba.callvault.system.health.RecordingRiskReasons.readerOverride = {
            com.baba.callvault.system.health.RecordingRiskReasons.Reading(
                batteryLimited = false, backgroundRestricted = false, hibernation = false, notificationsOff = false,
            )
        }
        try {
            KeepAliveBackupAlarm.onDelivered(context)
            KeepAliveBackupAlarm.onDelivered(context)
        } finally {
            com.baba.callvault.system.health.RecordingRiskReasons.readerOverride = null
        }
        val lines = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().lines()
        // Exactly one evaluation ran as BACKUP (the second delivery the same minute is not due), and no tick line.
        assertEquals(lines.toString(), 1, lines.count { it.contains("risk notice (backup)") })
        assertEquals(0, lines.count { it.contains("risk notice (tick)") })
    }

    @Test
    fun `a backup check that throws or hangs is logged and bounded, and the next one still runs`() {
        val ran = java.util.concurrent.atomic.AtomicBoolean(false)
        val lines = mutableListOf<String>()
        val started = System.nanoTime()
        BackupChecks.runAll(
            context,
            listOf(
                BackupCheck { throw IllegalStateException("boom") },
                BackupCheck { Thread.sleep(10_000) },
                BackupCheck { ran.set(true) },
            ),
        ) { synchronized(lines) { lines += it.render() } }
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(lines.toString(), lines.any { it.contains("backup check 1") && it.contains("failed: IllegalStateException") })
        assertTrue(lines.toString(), lines.any { it.contains("backup check 2") && it.contains("took longer than 2 s") })
        assertTrue(ran.get())
        assertTrue("bounded: $tookMs ms", tookMs < 6_000)
        assertFalse(lines.toString(), lines.any { it.contains("boom") })
    }
}
