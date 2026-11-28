/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.transcription.HeavyWorkNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §5.3, the adaptive step: a worker that saw a measured freeze in the last 30 days runs as foreground work once it has work, with
 * a silent notice on the existing heavy-work channel, type specialUse. Gated on device run 7 ([WorkerGapLog.FOREGROUND_STEP_ON]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetentionForegroundStepTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val store = object : WorkerGapLog.FreezeStore {
        var at: Long? = null
        override fun seenAt(worker: String) = at
        override fun mark(worker: String, at: Long) { this.at = at }
    }

    @Test
    fun `foreground only within 30 days of a measured freeze`() {
        assertFalse(WorkerGapLog.foregroundDue(store, "retention", now))
        store.at = now - 24 * 60 * 60_000L
        assertEquals(WorkerGapLog.FOREGROUND_STEP_ON, WorkerGapLog.foregroundDue(store, "retention", now))
        store.at = now - 31L * 24 * 60 * 60_000L
        assertFalse(WorkerGapLog.foregroundDue(store, "retention", now))
    }

    @Test
    fun `the clean-up notice is silent, on the heavy-work channel, special use, with no Stop action`() {
        val info = HeavyWorkNotification.forCleanUp(context)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, info.foregroundServiceType)
        assertEquals(4748, info.notificationId)
        assertEquals(HeavyWorkNotification.CLEAN_UP_NOTIFICATION_ID, info.notificationId)
        assertEquals("heavy_work", info.notification.channelId)
        assertEquals(0, info.notification.actions?.size ?: 0)
        assertEquals("Tidying up recordings", info.notification.extras.getString(NotificationCompat.EXTRA_TITLE))
        val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel("heavy_work")
        assertEquals(NotificationManager.IMPORTANCE_MIN, channel.importance)
    }

    @Test
    fun `the clean-up notice and the transcription notice are independent (round 2, M1)`() {
        val cleanUp = HeavyWorkNotification.forCleanUp(context)
        val transcription = HeavyWorkNotification.forWork(context, com.baba.callvault.R.string.heavy_work_notification_text)
        val copy = HeavyWorkNotification.forDriveCheck(context)
        assertTrue(setOf(cleanUp.notificationId, transcription.notificationId, copy.notificationId).size == 3)
        assertTrue(cleanUp.notificationId != com.baba.callvault.system.storage.FreeSpaceMonitor.NOTIFICATION_ID)
    }

    @Test
    fun `retention asks for the foreground after it knows it has work, and never on the off path`() {
        val sweep = G16dSource.body("system/storage/RetentionSweepWorker.kt", "private suspend fun sweepOnce(")
        val off = sweep.indexOf("Retention off and no size cap")
        val step = sweep.indexOf("goForegroundIfFrozen(")
        assertTrue(sweep, step > off && off >= 0)
        // Round 2, L2: only once it is known there is work (candidates exist), not for a night with nothing to delete.
        assertTrue(sweep, step > sweep.indexOf("val driveCandidates"))
        assertTrue(sweep, sweep.contains("isNotEmpty()) goForegroundIfFrozen(now)"))
        assertTrue(G16dSource.text("system/storage/RetentionSweepWorker.kt").contains("HeavyWorkNotification.forCleanUp("))
    }
}
