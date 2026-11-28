/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.data.recordings

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.AppLogger

/**
 * The quiet "this looks like your renamed recording: attach its transcript and notes?" offer. Posted at most once per
 * pair; the data moves only when the user taps Attach ([ForgottenRecordings.attach] re-checks everything then).
 */
internal object ForgottenAttachNotifier {

    private const val TAG = "CV:Forgotten"
    const val CHANNEL_ID = "forgotten_attach"
    private const val SUGGESTED_FILE = "cv_forgotten_suggested"
    private const val ID_BASE = 7500
    private const val ID_SPAN = 500

    private fun idFor(key: String) = ID_BASE + (key.hashCode() and Int.MAX_VALUE) % ID_SPAN

    /**
     * Notifies each (forgotten call, file) pair once, and counts it only when the notification was really posted: with no
     * permission the pair stays unseen and is tried again later. The offer is also shown in the app
     * ([ForgottenRecordings.pendingFor]), so it never depends on the notification. Returns how many were posted.
     */
    fun offer(context: Context, matches: List<ForgottenMatcher.Match>): Int {
        val store = context.getSharedPreferences(SUGGESTED_FILE, Context.MODE_PRIVATE)
        var posted = 0
        for (m in matches) {
            val pair = "${m.forgotten.key}|${m.to.name}"
            if (store.contains(pair)) continue
            if (!post(context, m)) continue
            // Committed once it is really up: a process kill must not bring the same notification back.
            store.edit().putLong(pair, System.currentTimeMillis()).commit()
            DriveCopyJournal.record(context, "forgotten call: offered to attach a forgotten call's data to a file that looks like it")
            posted++
        }
        return posted
    }

    private fun post(base: Context, m: ForgottenMatcher.Match): Boolean {
        val context = LocalizedContext.of(base)
        if (!PermissionChecks.hasNotificationPermission(context)) {
            DriveCopyJournal.record(base, "forgotten call: no notification permission; the offer was not shown")
            return false
        }
        ensureChannel(context)
        // Tapping opens the recording, whose own card shows what would be attached (with a No). The notification never
        // attaches by itself: its text keeps names off the lock screen, so a tap there would be blind.
        val open = PendingIntent.getActivity(
            context,
            idFor(m.forgotten.key),
            openIntent(context, m.to.name),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // No name in the text: the lock screen may show it.
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.forgotten_attach_title))
            .setContentText(context.getString(R.string.forgotten_attach_text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        return notify(context, idFor(m.forgotten.key), notification)
    }

    /** Opens the app on the recording [to]; its own card offers Attach and No. */
    fun openIntent(context: Context, to: String): Intent = Intent(context, com.baba.callvault.MainActivity::class.java).apply {
        setPackage(context.packageName)
        putExtra(com.baba.callvault.ui.navigation.OpenRecordingRequest.EXTRA, to)
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }

    fun cancel(context: Context, key: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(idFor(key)) }
    }

    @SuppressLint("MissingPermission") // Checked by the caller: hasNotificationPermission.
    private fun notify(context: Context, id: Int, notification: android.app.Notification): Boolean =
        runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
            .onFailure { AppLogger.w(TAG, "Could not post the attach offer: ${it.message}") }
            .isSuccess

    private fun ensureChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL_ID, context.getString(R.string.forgotten_attach_channel), NotificationManager.IMPORTANCE_LOW)
            .apply { setShowBadge(false) }
        runCatching { context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel) }
    }
}
