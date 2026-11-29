/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogSalt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager

/**
 * BabApps #447 (#289, N2-099, F4-3), through the real app-start wiring: on Android 11-13 an update's kill is
 * USER_REQUESTED "stop <pkg> due to installPackageLI". The 2-minute window around the CURRENT install time hides only
 * the newest update's kill; an earlier update inside the 3-day notice age was announced as "you stopped CallVault".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class UserStopNoticeTwoUpdatesTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val hour = 60L * 60 * 1000
    private val now = System.currentTimeMillis()
    private val ourPid = 4242
    private val notifications get() = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications

    @Before
    fun recordingOn() {
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
        AppPreferences(context).setRecordingState(RecordingState.ACTIVE)
    }

    @After
    fun unsalt() = LogSalt.resetForTest()

    private fun exit(atMillis: Long, description: String) {
        val am = shadowOf(context.getSystemService(ActivityManager::class.java)) as ShadowActivityManager
        am.addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setTimestamp(atMillis).setReason(ApplicationExitInfo.REASON_USER_REQUESTED).setDescription(description)
                .setPid(ourPid).setProcessName(context.packageName).build(),
        )
    }

    private fun installedAt(atMillis: Long) {
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).lastUpdateTime = atMillis
    }

    private fun updateKill(atMillis: Long) = exit(atMillis, "stop ${context.packageName} due to installPackageLI")

    @Test
    fun `two updates an hour apart within 3 days give no notice, no card and no missed-call blame`() {
        updateKill(now - 2 * hour)
        updateKill(now - hour)
        installedAt(now - hour)

        UserStopNotice.onAppStart(context)

        assertTrue("no stop notification", notifications.isEmpty())
        assertNull("no Home card", UserStopNotice.cardStopAt(context))
        assertEquals("nothing marked announced", 0L, AppPreferences(context).getStopNoticeNotifiedAt())
        assertFalse("a call now is not blamed on a stop", AppStopHistory.wasForceStoppedDuring(context, now))
    }

    @Test
    fun `a force stop after the two updates is still announced`() {
        updateKill(now - 2 * hour)
        updateKill(now - hour)
        installedAt(now - hour)
        exit(now - 10 * 60 * 1000, "[FORCE STOP] stop ${context.packageName} due to from pid 3887")

        UserStopNotice.onAppStart(context)

        assertEquals(1, notifications.size)
        assertNotNull(UserStopNotice.cardStopAt(context))
        assertEquals(now - 10 * 60 * 1000, AppPreferences(context).getStopNoticeNotifiedAt())
    }

    @Test
    fun `an unrecognised stop is announced with one skeleton line, written before it is marked announced`() {
        val at = now - hour
        exit(at, "stop ${context.packageName} due to oem cleaner 4711")
        val lineBeforeMark = mutableListOf<Boolean>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "stop_notice_notified_at") lineBeforeMark += skeletonLines().isNotEmpty()
        }
        val prefs = context.getSharedPreferences("callvault_prefs", Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            UserStopNotice.onAppStart(context)
            UserStopNotice.onAppStart(context)
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }

        assertEquals(1, notifications.size)
        // BabApps #484 D2 r2: an unknown stop text is never printed. Its shape ("oem cleaner <n>") is a salted key and its length (16) is a count, so the
        // same text groups across lines; the line is exactly this, nothing more.
        assertEquals(listOf("stop notice: unrecognised stop reason key=${Arg.key("oem cleaner <n>").render()} length=16"), skeletonLines())
        assertTrue(skeletonLines().single(), Regex("stop notice: unrecognised stop reason key=k:[0-9a-f]{16} length=16").matches(skeletonLines().single()))
        assertEquals("the line was there when the stop was marked announced", listOf(true), lineBeforeMark)
        assertEquals(at, AppPreferences(context).getStopNoticeNotifiedAt())
    }

    @Test
    fun `a known user stop writes no skeleton line`() {
        exit(now - hour, "[STOP APP] fully stop ${context.packageName}/0 by user request")

        UserStopNotice.onAppStart(context)

        assertEquals(1, notifications.size)
        assertTrue(skeletonLines().isEmpty())
    }

    @Test
    fun `with recording switched off nothing is announced or logged, and the stop is used up as before`() {
        AppPreferences(context).setRecordingState(RecordingState.STOPPED)
        val at = now - hour
        exit(at, "stop ${context.packageName} due to oem cleaner 4711")

        UserStopNotice.onAppStart(context)

        assertTrue(notifications.isEmpty())
        assertTrue(skeletonLines().isEmpty())
        assertEquals(at, AppPreferences(context).getStopNoticeNotifiedAt())
    }

    private fun skeletonLines(): List<String> =
        UsbDebuggingEvents.readForReport(context).orEmpty().lines()
            .filter { "unrecognised stop reason" in it }
            .map { it.substringAfter("call: ") }
}
