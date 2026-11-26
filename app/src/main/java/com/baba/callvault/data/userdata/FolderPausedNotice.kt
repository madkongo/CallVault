/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.baba.callvault.MainActivity
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.ui.navigation.NotificationDestination

/**
 * The one notice for "clean-up is paused because a configured folder cannot be read" (BabApps #431 round 4). Its own channel, so the
 * user can mute it without muting recording notices. Tapping it opens Home, where the card has the two actions. With the notification
 * permission denied nothing is posted and the card is the only place it shows (the caller logs that).
 */
object FolderPausedNotice {
    const val NOTIFICATION_ID = 4745
    const val CHANNEL_ID = "user_data_paused"

    /** Its own PendingIntent request code: identity ignores extras, so sharing the Status code would make them one object (round 5). */
    const val REQUEST_CODE = 5101

    /** True when a notice was posted. */
    fun post(context: Context): Boolean {
        if (!PermissionChecks.hasNotificationPermission(context)) return false
        val localized = LocalizedContext.of(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, localized.getString(R.string.paused_channel_name), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        val open = PendingIntent.getActivity(
            context, REQUEST_CODE,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(NotificationDestination.EXTRA, NotificationDestination.Status.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = localized.getString(R.string.paused_notif_text)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(localized.getString(R.string.paused_notif_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        return runCatching { manager.notify(NOTIFICATION_ID, notification) }.isSuccess
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) }
    }
}
