/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.baba.callvault.MainActivity
import com.baba.callvault.services.recording.RecordingNotificationHelper
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.permissions.PermissionChecks

/**
 * F13's one notification: "Freed 120 MB by emptying old trash" (string `trash_freed_space_notification`, contracts §5, added in every
 * locale by part C). Quiet channel: it reports what was done, nothing is asked of the user.
 */
internal object TrashNotice {

    /** Its own id ([com.baba.callvault.services.recording.SharedStatusNotice.ID] 4720 is never touched). */
    const val NOTIFICATION_ID = 4762

    /** Part C's string. Looked up by name until part C's strings land on this branch (merge order C first); then `R.string`. */
    private const val STRING_NAME = "trash_freed_space_notification"

    /** Posts the notice. Throws when it cannot (the string is missing, no permission): the caller logs it always-on. */
    @SuppressLint("MissingPermission")
    fun freed(context: Context, bytes: Long) {
        check(PermissionChecks.hasNotificationPermission(context)) { "no notification permission" }
        val localized = LocalizedContext.of(context)
        @Suppress("DiscouragedApi") // the one lookup by name, removed once part C's R.string exists on this branch
        val id = localized.resources.getIdentifier(STRING_NAME, "string", context.packageName)
        check(id != 0) { "string not found" }
        val text = localized.getString(id, Formatter.formatShortFileSize(localized, bytes))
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
            .setSmallIcon(android.R.drawable.ic_menu_delete)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }
}
