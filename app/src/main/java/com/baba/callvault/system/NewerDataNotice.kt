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
 * The notices for the library (G17-C, design W3-G17 §14.1; ids in AIDL-SLOTS.md). Each opens the app, which shows the card.
 * - [NOTIFICATION_ID] 4744: newer data, "CallVault can't show your recordings". Posted once per (database, found version) by the
 *   first component that reads the data as newer, so a downgrade that nobody opens the app for is still told. A later, different
 *   found version is told again.
 * - [LIBRARY_NOTIFICATION_ID] 4750 (r3, general r2 L1 + L2): the library was reported damaged and put aside, or it is HELD (left as
 *   it is; transcription, the catalog and Drive copies wait). Its own slot, so the downgrade notice and it never replace or cancel
 *   each other.
 * The once-keys are in the app's own prefs. With the notification permission denied nothing is posted (the card is then the only
 * place it shows) and no key is written, so it is tried again.
 */
object NewerDataNotice {
    /** AIDL-SLOTS.md: 4744, the "older than your data" downgrade notice (G17-C). */
    const val NOTIFICATION_ID = 4744

    /** AIDL-SLOTS.md: 4750, the damaged-library or HELD notice (G17-C r3). Also its PendingIntent's request code. */
    const val LIBRARY_NOTIFICATION_ID = 4750

    private const val PREFS = "schema_guard"
    private const val KEY_HELD_TOLD = "held_notice_told"

    fun postOnce(context: Context, db: SchemaGuard.Db, found: Int) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "newer_notice_${db.name.lowercase()}"
        if (prefs.getInt(key, -1) == found) return
        if (!post(app, NOTIFICATION_ID, R.string.newer_data_notif_title, R.string.newer_data_notif_text)) return
        prefs.edit().putInt(key, found).apply()
    }

    /** r2 M1: Android reported the library damaged and it was set aside (never deleted); a new one was started. Once per damaged file. */
    fun postCorrupt(context: Context) {
        post(context.applicationContext, LIBRARY_NOTIFICATION_ID, R.string.aside_corrupt_title, R.string.aside_corrupt_notif_text)
    }

    /**
     * r3 (general r2 L2): [db] is HELD. Told once until it is no longer held ([clearHeld]), so a library held across many process
     * starts (the keep-alive restarts the process) is one notice, not one per start.
     */
    fun postHeld(context: Context, db: SchemaGuard.Db) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val told = prefs.getStringSet(KEY_HELD_TOLD, emptySet()).orEmpty()
        if (db.name in told) return
        if (!post(app, LIBRARY_NOTIFICATION_ID, R.string.newer_data_held_title, R.string.aside_held_notif_text)) return
        prefs.edit().putStringSet(KEY_HELD_TOLD, told + db.name).apply()
    }

    /**
     * [db] is no longer held. Its once-key goes, and the 4750 notice is withdrawn when nothing else it may be telling is still
     * current: no database still held and no damaged library the user has not been shown ([untoldCorrupt]).
     */
    fun clearHeld(context: Context, db: SchemaGuard.Db, untoldCorrupt: Boolean) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val told = prefs.getStringSet(KEY_HELD_TOLD, emptySet()).orEmpty()
        if (db.name !in told) return
        val left = told - db.name
        prefs.edit().putStringSet(KEY_HELD_TOLD, left).apply()
        if (left.isEmpty() && !untoldCorrupt) cancelLibrary(app)
    }

    private fun post(context: Context, id: Int, titleRes: Int, textRes: Int): Boolean {
        if (!PermissionChecks.hasNotificationPermission(context)) return false
        val localized = LocalizedContext.of(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        RecordingNotificationHelper.ensureChannels(context)
        val open = PendingIntent.getActivity(
            context, id,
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
        return runCatching { manager.notify(id, notification) }.isSuccess
    }

    /** The downgrade notice (4744) only: the library notice (4750) is withdrawn by its own rule ([clearHeld], [cancelLibrary]). */
    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }

    /** The library notice (4750): when the user has seen the card it tells of ("Not now" / "Continue"), or nothing is left to tell. */
    fun cancelLibrary(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(LIBRARY_NOTIFICATION_ID) }
    }
}
