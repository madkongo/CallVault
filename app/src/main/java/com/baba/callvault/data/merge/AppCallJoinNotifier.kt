/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/** The quiet "join these two parts?" notification, and its Join button. */
internal object AppCallJoinNotifier {

    private const val TAG = "CV:AppCallJoin"
    const val CHANNEL_ID = "app_call_join"
    private const val ID_BASE = 7000
    private const val ID_SPAN = 500
    private const val SCHEME = "callvault-appcalljoin"
    const val ACTION_JOIN = "com.baba.callvault.action.APP_CALL_JOIN"

    private fun idFor(first: String) = ID_BASE + (first.hashCode() and Int.MAX_VALUE) % ID_SPAN

    fun dataUriFor(first: String, then: String): Uri = Uri.fromParts(SCHEME, first, then)

    fun post(base: Context, suggestion: AppCallJoinSuggestion.Suggestion) {
        val context = LocalizedContext.of(base)
        if (!PermissionChecks.hasNotificationPermission(context)) {
            DriveCopyJournal.record(context, SafeLine.of(LibraryLines.APPJOIN_NO_NOTIFICATION_PERMISSION))
            return
        }
        ensureChannel(context)
        val join = PendingIntent.getBroadcast(
            context,
            idFor(suggestion.first),
            Intent(context, AppCallJoinReceiver::class.java).setAction(ACTION_JOIN).setData(dataUriFor(suggestion.first, suggestion.then)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // The title names the app only, never the contact: the lock screen may show it.
        val title = context.getString(R.string.app_call_join_title, suggestion.app)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.app_call_join_text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .addAction(0, context.getString(R.string.app_call_join_action), join)
            .build()
        notify(context, idFor(suggestion.first), notification)
    }

    fun postFailed(base: Context, first: String, @Suppress("UNUSED_PARAMETER") then: String, failure: MergeFailure = MergeFailure.JOIN_FAILED) {
        val context = LocalizedContext.of(base)
        if (!PermissionChecks.hasNotificationPermission(context)) return
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentText(com.baba.callvault.ui.common.creationFailure(context,failure,false))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .build()
        notify(context, idFor(first), notification)
    }

    /** A Join tap that found the backups paused: nothing was merged, and the notification says so instead of staying silent. */
    fun postPaused(base: Context, first: String) {
        val context = LocalizedContext.of(base)
        if (!PermissionChecks.hasNotificationPermission(context)) return
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentText(context.getString(R.string.g09_frozen_toast))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .build()
        notify(context, idFor(first), notification)
    }

    fun cancel(context: Context, first: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(idFor(first)) }
    }

    @SuppressLint("MissingPermission") // Checked by the callers: hasNotificationPermission.
    private fun notify(context: Context, id: Int, notification: android.app.Notification) {
        runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
            .onFailure { AppLogger.w(TAG, "Could not post the join notification: ${it.message}") }
    }

    private fun ensureChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL_ID, context.getString(R.string.app_call_join_channel), NotificationManager.IMPORTANCE_LOW)
            .apply { setShowBadge(false) }
        runCatching { context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel) }
            .onFailure { AppLogger.w(TAG, "Could not create the join channel: ${it.message}") }
    }
}

/** Join tapped on the notification. Not exported: only our own notification sends it. */
class AppCallJoinReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AppCallJoinNotifier.ACTION_JOIN) return
        val data = intent.data ?: return
        val first = data.schemeSpecificPart ?: return
        val then = data.fragment ?: return
        // Off the broadcast thread: the merge can take a while.
        AppCallJoinWorker.enqueue(context.applicationContext, first, then)
        AppCallJoinNotifier.cancel(context.applicationContext, first)
    }
}
