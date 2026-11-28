/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.baba.callvault.MainActivity
import com.baba.callvault.R
import com.baba.callvault.data.SchemaGuard
import com.baba.callvault.services.recording.RecordingNotificationHelper
import com.baba.callvault.system.permissions.PermissionChecks


/**
 * The one notice for newer data (G17-C, design W3-G17 §14.1; id 4744 in AIDL-SLOTS.md): "CallVault can't show your recordings".
 * Posted once per (database, found version) by the first component that reads the data as newer, so a downgrade that nobody opens
 * the app for (calls still record to the folder) is still told. Tapping it opens the app, which shows the "newer data" card.
 * The once-key is in the app's own prefs; a later, different found version is told again. With the notification permission
 * denied nothing is posted (the card is then the only place it shows) and the key is not written, so it is tried again.
 */
object NewerDataNotice {
    /** AIDL-SLOTS.md: 4744, the "older than your data" downgrade notice (G17-C). */
    const val NOTIFICATION_ID = 4744

    private const val PREFS = "schema_guard"

    fun postOnce(context: Context, db: SchemaGuard.Db, found: Int) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "newer_notice_${db.name.lowercase()}"
        if (prefs.getInt(key, -1) == found) return
        if (!post(app, R.string.newer_data_notif_title, R.string.newer_data_notif_text)) return
        prefs.edit().putInt(key, found).apply()
    }

    /**
     * r2 M1: Android reported the library damaged and it was set aside (never deleted); a new one was started. Same slot (4744): it is
     * the one "your library" notice. Posted each time it happens, which is once per damaged file.
     */
    fun postCorrupt(context: Context) {
        post(context.applicationContext, R.string.aside_corrupt_title, R.string.aside_corrupt_notif_text)
    }

    private fun post(context: Context, titleRes: Int, textRes: Int): Boolean {
        if (!PermissionChecks.hasNotificationPermission(context)) return false
        val localized = LocalizedContext.of(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        RecordingNotificationHelper.ensureChannels(context)
        val open = PendingIntent.getActivity(
            context, NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = localized.getString(textRes)
        val notification = NotificationCompat.Builder(context, RecordingNotificationHelper.CHANNEL_ID_ERROR)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(localized.getString(titleRes))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        return runCatching { manager.notify(NOTIFICATION_ID, notification) }.isSuccess
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }
}
