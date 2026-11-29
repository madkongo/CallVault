/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.recording.KeepAliveDownNotice.Decision
import com.baba.callvault.services.recording.KeepAliveDownNotice.Trigger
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
import java.time.Duration

/**
 * N2-018 / #421 (design §2.1): the keep-alive-down notice 4741, posted from outside the keep-alive (the app-start refusal
 * after a 15 s settle, a refused retry, the give-up), never on STOPPED or before setup, cleared by any start and by stop(),
 * and its Restart now action a plain start that still honours STOPPED. Through the real start paths and worker.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveDownNoticeTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = context.getSystemService(NotificationManager::class.java)

    private class Refusing(base: Context) : ContextWrapper(base) {
        override fun startForegroundService(service: Intent?): android.content.ComponentName? =
            throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")
    }

    @Before
    fun setUp() {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        KeepAliveStartLog.forgetForTest()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setAdbPaired(true)
        nm.cancelAll()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() { KeepAliveStartLog.drainForTest() }

    private fun drain(): String { KeepAliveStartLog.drainForTest(); return UsbDebuggingEvents.readForReport(context).orEmpty() }
    private fun downShown() = shadowOf(nm).getNotification(KeepAliveDownNotice.ID) != null
    private fun settle() { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(com.baba.callvault.services.call.ForegroundStartGuard.SETTLE_MS)) }

    private fun runRetry(ctx: Context, attempt: Int) {
        TestListenableWorkerBuilder<KeepAliveRetry.KeepAliveRetryWorker>(ctx)
            .setInputData(Data.Builder().putInt(KeepAliveRetry.KEY_ATTEMPT, attempt).build()).build().doWork()
    }

    // ---- the decision table (§2.1) ----

    @Test
    fun `decision table rows`() {
        assertEquals(Decision.POST, KeepAliveDownNotice.decide(Trigger.APP_START, running = false, stopped = false, setupDone = true, callNoticeUp = false))
        assertEquals(Decision.NOT_NEEDED_RUNNING, KeepAliveDownNotice.decide(Trigger.APP_START, running = true, stopped = false, setupDone = true, callNoticeUp = false))
        assertEquals(Decision.STOPPED, KeepAliveDownNotice.decide(Trigger.RETRY, running = false, stopped = true, setupDone = true, callNoticeUp = false))
        assertEquals(Decision.SETUP_NOT_DONE, KeepAliveDownNotice.decide(Trigger.BACKUP_ALARM, running = false, stopped = false, setupDone = false, callNoticeUp = false))
        assertEquals(Decision.CALL_NOTICE_UP, KeepAliveDownNotice.decide(Trigger.RETRY, running = false, stopped = false, setupDone = true, callNoticeUp = true))
        // An unreadable active-notification list posts: at worst both are shown, never neither (M3).
        assertEquals(Decision.POST, KeepAliveDownNotice.decide(Trigger.RETRY, running = false, stopped = false, setupDone = true, callNoticeUp = null))
        // A setup state that cannot be read is not "not set up": the keep-alive is known down, so the user is told.
        assertEquals(Decision.POST, KeepAliveDownNotice.decide(Trigger.GAVE_UP, running = false, stopped = false, setupDone = null, callNoticeUp = false))
        // The service's own startForeground failed: it is going down although onDestroy has not cleared isRunning yet.
        assertEquals(Decision.POST, KeepAliveDownNotice.decide(Trigger.START_FOREGROUND_FAILED, running = true, stopped = false, setupDone = true, callNoticeUp = false))
    }

    // ---- the app-start refusal and its 15 s settle ----

    @Test
    fun `a refused app start posts 4741 after the settle, not before`() {
        DaemonKeepAliveService.startAtAppStart(Refusing(context))
        drain()
        assertFalse("not before the settle", downShown())
        settle()
        val t = drain()
        assertTrue(downShown())
        assertTrue(t, t.contains("keepalive-down notice: posted trigger=app-start exempt="))
    }

    @Test
    fun `a keep-alive that came up within the settle gets no notice`() {
        DaemonKeepAliveService.startAtAppStart(Refusing(context))
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java)).create()
        try {
            settle()
            val t = drain()
            assertFalse(downShown())
            assertTrue(t, t.contains("keepalive-down notice: not needed, started meanwhile"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `recording stopped by the user never posts and cancels a standing notice`() {
        KeepAliveDownNotice.evaluateAndPost(context, Trigger.RETRY)
        assertTrue(downShown())
        AppPreferences(context).setRecordingState(RecordingState.STOPPED)
        assertEquals(Decision.STOPPED, KeepAliveDownNotice.evaluateAndPost(context, Trigger.RETRY))
        assertFalse(downShown())
    }

    @Test
    fun `setup not finished never posts`() {
        AppPreferences(context).setAdbPaired(false)
        assertEquals(Decision.SETUP_NOT_DONE, KeepAliveDownNotice.evaluateAndPost(context, Trigger.BACKUP_ALARM))
        assertFalse(downShown())
    }

    @Test
    fun `notifications off says NOT shown with the reason and nothing is recorded as told`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        KeepAliveDownNotice.evaluateAndPost(context, Trigger.RETRY)
        val t = drain()
        assertTrue(t, t.contains("keepalive-down notice: NOT shown (NotificationsOff)"))
        assertFalse(t, t.contains("keepalive-down notice: posted"))
    }

    // ---- the retry chain ----

    @Test
    fun `a refused retry posts 4741 at once`() {
        runRetry(Refusing(context), 1)
        val t = drain()
        assertTrue(downShown())
        assertTrue(t, t.contains("keepalive-down notice: posted trigger=retry exempt=false"))
    }

    @Test
    fun `a refused retry on an exempt phone is posted and called unexpected`() {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, true)
        runRetry(Refusing(context), 1)
        val t = drain()
        assertTrue(downShown())
        assertTrue(t, t.contains("exempt=true (unexpected)"))
    }

    @Test
    fun `the give-up posts 4741`() {
        KeepAliveRetry.schedule(context, KeepAliveRetry.MAX_ATTEMPTS + 1, KeepAliveRetry.Why.START_REFUSED_AGAIN)
        val t = drain()
        assertTrue(downShown())
        assertTrue(t, t.contains("keepalive-down notice: posted trigger=gave-up"))
    }

    // ---- clearing ----

    @Test
    fun `a keep-alive that reaches the foreground clears 4741`() {
        KeepAliveDownNotice.evaluateAndPost(context, Trigger.RETRY)
        assertTrue(downShown())
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(context, DaemonKeepAliveService::class.java))
        try {
            controller.create().startCommand(0, 1)
            drain()
            assertFalse(downShown())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `stop clears 4741`() {
        KeepAliveDownNotice.evaluateAndPost(context, Trigger.RETRY)
        assertTrue(downShown())
        DaemonKeepAliveService.stop(context)
        drain()
        assertFalse(downShown())
    }

    // ---- Restart now ----

    @Test
    fun `Restart now is an immutable foreground-service start of the keep-alive with the notice action`() {
        val pi = KeepAliveDownNotice.restartIntent(context)
        val s = shadowOf(pi)
        assertTrue(s.isForegroundServiceIntent)
        assertTrue(s.isImmutable)
        assertEquals(DaemonKeepAliveService::class.java.name, s.savedIntent.component?.className)
        assertEquals(KeepAliveDownNotice.ACTION_RESTART_FROM_NOTICE, s.savedIntent.action)
    }

    @Test
    fun `4741 carries Restart now and Allow in background`() {
        KeepAliveDownNotice.evaluateAndPost(context, Trigger.RETRY)
        val n = shadowOf(nm).getNotification(KeepAliveDownNotice.ID)
        assertNotNull(n)
        val labels = n!!.actions.map { it.title.toString() }
        assertEquals(listOf(context.getString(com.baba.callvault.R.string.keepalive_down_action_restart), context.getString(com.baba.callvault.R.string.keepalive_down_action_allow)), labels)
        assertTrue(shadowOf(n.actions[0].actionIntent).isForegroundServiceIntent)
        assertTrue(shadowOf(n.actions[1].actionIntent).isActivityIntent)
    }

    @Test
    fun `a tap on Restart now starts the keep-alive and says so`() {
        val controller = Robolectric.buildService(
            DaemonKeepAliveService::class.java,
            Intent(context, DaemonKeepAliveService::class.java).setAction(KeepAliveDownNotice.ACTION_RESTART_FROM_NOTICE),
        )
        try {
            controller.create().startCommand(0, 1)
            val t = drain()
            assertTrue(t, t.contains("keep-alive started from the down notice"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `a tap on Restart now while recording is stopped does not keep the keep-alive`() {
        AppPreferences(context).setRecordingState(RecordingState.STOPPED)
        val controller = Robolectric.buildService(
            DaemonKeepAliveService::class.java,
            Intent(context, DaemonKeepAliveService::class.java).setAction(KeepAliveDownNotice.ACTION_RESTART_FROM_NOTICE),
        )
        try {
            controller.create().startCommand(0, 1)
            val t = drain()
            assertTrue(t, t.contains("Restart now tapped while recording is stopped"))
            assertFalse(t, t.contains("keep-alive started from the down notice"))
            assertNull(shadowOf(nm).getNotification(KeepAliveDownNotice.ID))
        } finally {
            controller.destroy()
        }
    }
}
