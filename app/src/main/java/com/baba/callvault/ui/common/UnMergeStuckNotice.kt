/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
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
 * The one notice of an un-merge the automatic resume gave up on (BabApps #582, review round 3): it says which recording, and that the restored
 * calls and the original are kept. It stays in the shade until the person swipes it away (its own tag per recording, so a second stuck
 * un-merge has its own). Without the notification permission the same words go to a toast, so it is never silent. Never throws.
 */
internal object UnMergeStuckNotice {

    /** Its own id; 4720 ([com.baba.callvault.services.recording.SharedStatusNotice.ID]) is never touched. */
    const val NOTIFICATION_ID = 4764

    /** True when the person was told (a notification posted, or the toast queued); false means try again at the next start. */
    @SuppressLint("MissingPermission")
    fun show(context: Context, mergedName: String, rowGone: Boolean): Boolean = try {
        val words = if (rowGone) R.string.unmerge_resume_stuck_cleanup else R.string.unmerge_resume_stuck
        val text = LocalizedContext.of(context).getString(words, mergedName)
        if (PermissionChecks.hasNotificationPermission(context)) {
            RecordingNotificationHelper(context).createNotificationChannels()
            val open = PendingIntent.getActivity(
                context, NOTIFICATION_ID,
                Intent(context, MainActivity::class.java).apply {
                    setPackage(context.packageName)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, RecordingNotificationHelper.CHANNEL_ID_QUIET)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build()
            NotificationManagerCompat.from(context).notify(UnMergeRun.ownerKeyOf(mergedName), NOTIFICATION_ID, notification)
        } else {
            Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
        }
        true
    } catch (e: Exception) {
        CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(NOTICE_STEP), Arg.cls(e)))
        false
    }

    private const val NOTICE_STEP = 6
}
