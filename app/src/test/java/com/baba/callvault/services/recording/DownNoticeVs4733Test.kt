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
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.call.RecordingServiceCommander
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * M3 (design §2.1, one message per cause): a call start refused posts 4733, which cancels 4741 and carries the same Restart
 * now action; while 4733 is up, 4741 is not posted again. Through the real commander and the real notice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownNoticeVs4733Test {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = context.getSystemService(NotificationManager::class.java)

    /** The call path's context: its foreground start is refused as Android refuses it in the background. */
    private class Refusing(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun startForegroundService(service: Intent?): android.content.ComponentName? =
            throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")
    }

    @Before
    fun setUp() {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setAdbPaired(true)
        nm.cancelAll()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() { KeepAliveStartLog.drainForTest() }

    private fun shown(id: Int) = shadowOf(nm).getNotification(id) != null

    private fun refuseACallStart() =
        RecordingServiceCommander(Refusing(context)).send(RecordingForegroundService.ACTION_START_RECORDING)

    @Test
    fun `a refused call start posts 4733 and takes 4741 down`() {
        KeepAliveDownNotice.evaluateAndPost(context, KeepAliveDownNotice.Trigger.RETRY)
        assertTrue(shown(KeepAliveDownNotice.ID))
        refuseACallStart()
        assertTrue(shown(RecordingNotificationHelper.BATTERY_EXEMPTION_NOTIFICATION_ID))
        assertFalse("never both for one cause", shown(KeepAliveDownNotice.ID))
    }

    @Test
    fun `4733 gains Restart now, the same keep-alive start as 4741`() {
        refuseACallStart()
        val n = shadowOf(nm).getNotification(RecordingNotificationHelper.BATTERY_EXEMPTION_NOTIFICATION_ID)
        assertNotNull(n)
        val restart = n!!.actions.firstOrNull { it.title.toString() == context.getString(R.string.keepalive_down_action_restart) }
        assertNotNull("Restart now on 4733", restart)
        val s = shadowOf(restart!!.actionIntent)
        assertTrue(s.isForegroundServiceIntent)
        assertEquals(KeepAliveDownNotice.ACTION_RESTART_FROM_NOTICE, s.savedIntent.action)
        assertEquals(DaemonKeepAliveService::class.java.name, s.savedIntent.component?.className)
    }

    @Test
    fun `while 4733 is up 4741 is not posted again`() {
        refuseACallStart()
        assertEquals(KeepAliveDownNotice.Decision.CALL_NOTICE_UP, KeepAliveDownNotice.evaluateAndPost(context, KeepAliveDownNotice.Trigger.BACKUP_ALARM))
        assertFalse(shown(KeepAliveDownNotice.ID))
        KeepAliveStartLog.drainForTest()
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("the refused-call notice 4733 is up"))
    }

    @Test
    fun `once 4733 is gone 4741 may come back`() {
        refuseACallStart()
        nm.cancel(RecordingNotificationHelper.BATTERY_EXEMPTION_NOTIFICATION_ID)
        assertEquals(KeepAliveDownNotice.Decision.POST, KeepAliveDownNotice.evaluateAndPost(context, KeepAliveDownNotice.Trigger.BACKUP_ALARM))
        assertTrue(shown(KeepAliveDownNotice.ID))
    }
}
