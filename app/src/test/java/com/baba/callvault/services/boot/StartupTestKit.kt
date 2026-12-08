/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.ReadinessNoticeText
import io.mockk.every
import io.mockk.mockkObject
import org.robolectric.Shadows.shadowOf
import java.io.File

/** Shared set-up of the BabApps #538 Robolectric tests: a clock, an inline launcher, a clean always-on log, and the notices on screen. */
internal object StartupTestKit {
    const val BOOT_COUNT = 7
    var elapsed = 0L

    fun reset(app: Application) {
        StartupWindow.resetForTest()
        StartupNotices.resetForTest()
        app.getSharedPreferences("cv_startup_window", Context.MODE_PRIVATE).edit().clear().commit()
        elapsed = 5_000L
        StartupWindow.elapsedNow = { elapsed }
        StartupWindow.wallNow = { 1_700_000_000_000L + elapsed }
        StartupWindow.bootCountOf = { BOOT_COUNT }
        StartupWindow.onMainThread = { false }
        StartupWindow.shizukuNotInstalled = { false }
        StartupNotices.launcher = { work -> work() }
        StartupNotices.keepAliveRunning = { true }
        File(app.filesDir, "usb_debugging_events.txt").delete()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(true)
        manager.cancelAll()
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        com.baba.callvault.services.recording.RecorderDownState.alerted = false
    }

    /** The one diagnosis, fixed: what [ReadinessNoticeText.current] says for the rest of the test. */
    fun cause(notice: ReadinessNotice) {
        mockkObject(ReadinessNoticeText)
        every { ReadinessNoticeText.current(any(), any(), any()) } returns notice
    }

    fun log(app: Context): String = UsbDebuggingEvents.readForReport(app).orEmpty()

    fun ids(app: Context): Set<Int> = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.let {
        shadowOf(app.getSystemService(NotificationManager::class.java)).activeNotifications.map { n -> n.id }.toSet()
    }

    /** A bare notice under [id], standing for whatever posted it. */
    fun stand(app: Context, id: Int) {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("t", "t", NotificationManager.IMPORTANCE_LOW))
        manager.notify(id, Notification.Builder(app, "t").setSmallIcon(android.R.drawable.stat_sys_warning).setContentTitle("t").build())
    }
}
