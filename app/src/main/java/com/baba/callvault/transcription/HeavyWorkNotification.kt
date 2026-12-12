/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext

/**
 * Keeps a long on-device job alive by making it visible.
 *
 * Transcription and summarisation both run for minutes and hold hundreds of megabytes — a whisper model
 * and, for a summary, a multi-gigabyte language model. As plain `CoroutineWorker`s they ran at
 * **cached-process priority**, which is the first thing Android reclaims under memory pressure. The
 * failure that produces is perfectly circular: the job is killed *because* it is using memory, halfway
 * through, having produced nothing, after the user has waited.
 *
 * A foreground service is the only way to tell Android this work is worth keeping. The cost is that the
 * user must be told too, which is the correct trade rather than a nuisance: their phone is about to get
 * warm and use noticeable battery, and a silent explanation-free slowdown is worse than a notification.
 *
 * The channel is **IMPORTANCE_MIN** — present in the shade, no sound, no vibration, no heads-up.
 */
object HeavyWorkNotification {

    private const val CHANNEL_ID = "heavy_work"

    /** Distinct from the recording notifications, which must never be crowded out by this. The transcription run's own id. */
    internal const val NOTIFICATION_ID = 42

    /**
     * One id per foreground worker (BabApps #576, round 2): WorkManager keys a foreground start by notification id, and a worker that
     * ended used to take down the notice of another that shared its id (and a wait for "my notification" could be satisfied by the
     * other's). The summary run, the model copy and the Drive catch-up each have their own; the Drive copy keeps 43, the clean-up 4748.
     */
    internal const val SUMMARY_NOTIFICATION_ID = 4764
    internal const val MODEL_TRANSFER_NOTIFICATION_ID = 4765
    internal const val DRIVE_CATCH_UP_NOTIFICATION_ID = 4766

    /**
     * A [ForegroundInfo] describing the running job, for `setForeground`.
     *
     * @param titleRes what the user is told is happening. Naming the actual task matters: "CallVault is
     *   busy" invites the reader to guess, and the honest answer — their own recording is being turned
     *   into text — is also the reassuring one.
     */
    fun forWork(base: Context, titleRes: Int, notificationId: Int = NOTIFICATION_ID): ForegroundInfo {
        val context = LocalizedContext.of(base)
        ensureChannel(context)

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(titleRes))
            .setContentText(context.getString(R.string.heavy_work_notification_text))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()

        // The type must match what the manifest declares for WorkManager's service, or Android 14+
        // refuses to start it at all.
        return ForegroundInfo(
            notificationId,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    /** Its own id, so a Drive copy and a transcription running together each keep their notification. */
    internal const val DRIVE_COPY_NOTIFICATION_ID = 43

    /** The retention clean-up's own id (G16-D round 2, M1; assigned by the coordinator in AIDL-SLOTS.md). */
    internal const val CLEAN_UP_NOTIFICATION_ID = 4748

    /**
     * The scheduled Drive copy, with a counter, a bar and "Stop for now" (chosen 2026-11-03, option C).
     *
     * Same silent channel as transcription. Being foreground is what lets a big backlog run past Android's
     * ~10-minute limit for background jobs (Honor BVL-N49, 2026-11-03).
     */
    fun forDriveCopy(base: Context, copied: Int, total: Int, stop: PendingIntent): ForegroundInfo {
        val context = LocalizedContext.of(base)
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(context.getString(R.string.drive_copy_title))
            .setContentText(context.getString(R.string.drive_copy_progress, copied, total))
            .setProgress(total, copied, false)
            .addAction(0, context.getString(R.string.drive_copy_stop), stop)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
        return ForegroundInfo(DRIVE_COPY_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    /**
     * "Checking Drive copies" (G16 §4.3): the move proofs' foreground notice, on the Drive copy's id by default (the catch-up worker passes its own). No Stop action: the catch-up
     * stops on its own `isStopped` and never touches the sweep's DriveCopyStop (checklist 1).
     */
    fun forDriveCheck(base: Context, notificationId: Int = DRIVE_COPY_NOTIFICATION_ID): ForegroundInfo {
        val context = LocalizedContext.of(base)
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(context.getString(R.string.drive_checking_copies))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
        return ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    /**
     * "Tidying up recordings" (G16 §5.3): the retention sweep's foreground notice on a phone where a freeze of the background work was
     * measured in the last 30 days. Silent, on this channel, no Stop action (the sweep stops on its own `isStopped`). Its own id
     * ([CLEAN_UP_NOTIFICATION_ID]): WorkManager tracks foreground work by notification id, so sharing transcription's would let the
     * first worker to end take the other's notice and foreground standing with it.
     */
    fun forCleanUp(base: Context): ForegroundInfo {
        val context = LocalizedContext.of(base)
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.g16d_cleanup_title))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
        return ForegroundInfo(CLEAN_UP_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    /** Idempotent: creating an existing channel updates nothing the user has since changed. */
    private fun ensureChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.heavy_work_channel_name),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            setShowBadge(false)
            enableVibration(false)
            enableLights(false)
            setSound(null, null)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}
