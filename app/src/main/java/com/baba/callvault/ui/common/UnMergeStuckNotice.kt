/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.baba.callvault.MainActivity
import com.baba.callvault.R
import com.baba.callvault.data.merge.UnMergeRun
import com.baba.callvault.services.recording.RecordingNotificationHelper
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines

/**
 * The one notice of an un-merge the automatic resume gave up on (BabApps #582, rounds 3 and 4): it says which recording (the label the list
 * shows, never the file name), and what is kept. It stays in the shade until the person swipes it away or the un-merge ends (its own tag per
 * recording, so a second stuck un-merge has its own), and the lock screen shows only that something could not be finished. The Home card is
 * the other half: when this cannot be posted (no permission, notifications or its channel off) the person is not told here and the next start
 * tries again; the card shows meanwhile. Never throws.
 */
internal object UnMergeStuckNotice {

    /** Its own id; 4720 ([com.baba.callvault.services.recording.SharedStatusNotice.ID]) is never touched. 4763-4766 belong to the summary worker. */
    const val NOTIFICATION_ID = 4767

    /** Why the notice is withdrawn, for the always-on line. */
    enum class Why { ENDED, GONE }

    /** What [show] did. Only [POSTED] means the person was told here. */
    enum class Shown { POSTED, NO_PERMISSION, NOTIFICATIONS_OFF, CHANNEL_OFF, THREW }

    /** Whether a notification can be posted now, and if not, why. */
    fun canPost(context: Context): Shown {
        if (!PermissionChecks.hasNotificationPermission(context)) return Shown.NO_PERMISSION
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return Shown.NOTIFICATIONS_OFF
        RecordingNotificationHelper(context).createNotificationChannels()
        val channel = manager.getNotificationChannel(RecordingNotificationHelper.CHANNEL_ID_QUIET)
        return if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) Shown.CHANNEL_OFF else Shown.POSTED
    }

    @SuppressLint("MissingPermission")
    fun show(context: Context, item: UnMergeParked.Item): Shown = try {
        val can = canPost(context)
        if (can != Shown.POSTED) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.NOTICE_NOT_POSTED, Arg.code(can)))
            can
        } else {
            val localized = LocalizedContext.of(context)
            val text = UnMergeParked.text(context, item)
            val open = PendingIntent.getActivity(
                context, NOTIFICATION_ID,
                Intent(context, MainActivity::class.java).apply {
                    setPackage(context.packageName)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            // The lock screen may show that something could not be finished, never which call it was.
            val public = NotificationCompat.Builder(context, RecordingNotificationHelper.CHANNEL_ID_QUIET)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentText(localized.getString(R.string.unmerge_notice_public))
                .build()
            val notification = NotificationCompat.Builder(context, RecordingNotificationHelper.CHANNEL_ID_QUIET)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(public)
                .build()
            NotificationManagerCompat.from(context).notify(UnMergeRun.ownerKeyOf(item.mergedName), NOTIFICATION_ID, notification)
            Shown.POSTED
        }
    } catch (e: Exception) {
        CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(NOTICE_STEP), Arg.cls(e)))
        Shown.THREW
    }

    /** Withdraws the notice of [mergedName] (its un-merge ended, or its merged call is gone). One always-on line; never throws. */
    fun cancel(context: Context, mergedName: String, why: Why) {
        try {
            NotificationManagerCompat.from(context).cancel(UnMergeRun.ownerKeyOf(mergedName), NOTIFICATION_ID)
            CallEndLog.record(context, SafeLine.of(UnMergeLines.NOTICE_CLEARED, Arg.code(why)))
        } catch (e: Exception) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(NOTICE_STEP), Arg.cls(e)))
        }
    }

    private const val NOTICE_STEP = 6
}
