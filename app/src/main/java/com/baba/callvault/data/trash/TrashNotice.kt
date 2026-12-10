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

    private const val PREFS = "trash_notice"
    private const val KEY_BYTES = "last_freed_bytes"
    private const val KEY_AT = "last_freed_at"

    /** What the low-space step last freed, for the trash screen (review M3); [at] 0 = never, or the user has seen it. */
    data class LastFreed(val bytes: Long, val at: Long)

    /**
     * Tells the user. The figure is ALWAYS kept for the trash screen first (review M3: without the notification permission it is the
     * only way the user learns why the trash shrank), then the notification is posted. Throws when that cannot be posted (the string
     * is missing, no permission): the caller logs it always-on; the kept figure stands.
     */
    @SuppressLint("MissingPermission")
    fun freed(context: Context, bytes: Long, now: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_BYTES, bytes).putLong(KEY_AT, now).apply()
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

    /** The last freed figure, or null when there is none to show. Part C's trash screen reads it and calls [seen] once shown. */
    fun lastFreed(context: Context): LastFreed? = runCatching {
        val p = prefs(context)
        LastFreed(p.getLong(KEY_BYTES, 0L), p.getLong(KEY_AT, 0L)).takeIf { it.at > 0L && it.bytes > 0L }
    }.getOrNull()

    /** The user has seen the figure: it is not shown again. */
    fun seen(context: Context) {
        runCatching { prefs(context).edit().remove(KEY_BYTES).remove(KEY_AT).apply() }
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
