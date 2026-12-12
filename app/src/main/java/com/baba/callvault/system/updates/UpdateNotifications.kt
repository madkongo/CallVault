/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.baba.callvault.MainActivity
import com.baba.callvault.ui.navigation.NotificationDestination
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.permissions.PermissionChecks

/**
 * Notifications for the in-app updater: "update available" (manual mode), and the
 * success/failure result that BOTH modes report after an install attempt.
 */
object UpdateNotifications {

    private const val CHANNEL_ID = "app_updates"

    // Own ids since review C36. They used to be 4716-4718, which SilentFailureNotifier also posts and clears
    // ("cannot record" is cleared on every ready tick, taking "update available" with it).
    private const val AVAILABLE_NOTIFICATION_ID = 4729
    private const val RESULT_NOTIFICATION_ID = 4730
    private const val PROGRESS_NOTIFICATION_ID = 4731

    /** Every id this object posts, for the uniqueness guard test. */
    internal val ALL_IDS = listOf(AVAILABLE_NOTIFICATION_ID, RESULT_NOTIFICATION_ID, PROGRESS_NOTIFICATION_ID)

    /**
     * Opens the running window (onNewIntent) or creates one, never a second one on top (review C150). Same flags as
     * the other notices that carry a destination.
     */
    internal fun openAppIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(NotificationDestination.EXTRA, NotificationDestination.Update.key)

    /** "vX.Y.Z is available" — tapping opens the app, where the Home banner offers Update. */
    fun showUpdateAvailable(context: Context, tag: String) {
        val openApp = PendingIntent.getActivity(
            // Request code 0 was shared with the debug-logging reminder, and the two Intents are
            // identical as far as PendingIntent identity is concerned — so they were one object, and
            // whichever posted last would have decided where both of them led once they started
            // carrying a destination. See NotificationDestination.requestCode.
            context, NotificationDestination.Update.requestCode,
            openAppIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        post(
            context, AVAILABLE_NOTIFICATION_ID,
            title = LocalizedContext.of(context).getString(R.string.update_notif_available_title, tag.removePrefix("v")),
            text = LocalizedContext.of(context).getString(R.string.update_notif_available_text),
            contentIntent = openApp
        )
    }

    /** C3: "Update ready, tap to install", after a call held the install back. Same id and tap path as "available". */
    fun showUpdateReady(context: Context, tag: String) {
        val openApp = PendingIntent.getActivity(
            context, NotificationDestination.Update.requestCode,
            openAppIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        post(
            context, AVAILABLE_NOTIFICATION_ID,
            title = LocalizedContext.of(context).getString(R.string.update_notif_ready_title, tag.removePrefix("v")),
            text = LocalizedContext.of(context).getString(R.string.update_notif_ready_text),
            contentIntent = openApp
        )
    }

    /**
     * The update is downloaded and checked but not installed, because the tap that asked for the install is too old (W3-G17 3.3, 14.2).
     * Same id and tap path as "available": the Home banner then says "Downloaded" and one tap installs it.
     */
    fun showDownloaded(context: Context, tag: String) {
        val openApp = PendingIntent.getActivity(
            context, NotificationDestination.Update.requestCode,
            openAppIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        post(
            context, AVAILABLE_NOTIFICATION_ID,
            title = LocalizedContext.of(context).getString(R.string.update_notif_downloaded_title, tag.removePrefix("v")),
            text = LocalizedContext.of(context).getString(R.string.update_notif_downloaded_text),
            contentIntent = openApp
        )
    }

    /**
     * #116 (a): the install was held because there is no Wi-Fi now and no off-Wi-Fi listener is armed, so the recorder could not come
     * back after the update. Same id and tap path as "available"; the user's second tap installs anyway.
     */
    fun showUpdateHeldOffWifi(context: Context, tag: String) {
        val openApp = PendingIntent.getActivity(
            context, NotificationDestination.Update.requestCode,
            openAppIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        post(
            context, AVAILABLE_NOTIFICATION_ID,
            title = LocalizedContext.of(context).getString(R.string.update_notif_ready_title, tag.removePrefix("v")),
            text = LocalizedContext.of(context).getString(R.string.update_notif_held_off_wifi_text),
            contentIntent = openApp
        )
    }

    /**
     * Ongoing "Downloading update… N%" notification — the only feedback the user has once the app's
     * own UI is torn down by the install, so it's posted for BOTH the auto and manual paths.
     */
    fun showDownloadProgress(context: Context, percent: Int) {
        if (!PermissionChecks.hasNotificationPermission(context)) return
        createChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(LocalizedContext.of(context).getString(R.string.update_notif_downloading_title))
            .setContentText("$percent%")
            .setProgress(100, percent.coerceIn(0, 100), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                .notify(PROGRESS_NOTIFICATION_ID, notification)
        }
    }

    /** Ongoing indeterminate "Installing update…" notification (download done, pm install running). */
    fun showInstalling(context: Context) {
        if (!PermissionChecks.hasNotificationPermission(context)) return
        createChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(LocalizedContext.of(context).getString(R.string.update_notif_installing_title))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                .notify(PROGRESS_NOTIFICATION_ID, notification)
        }
    }

    /**
     * "Tap to finish the update" (W3-G17 2.5): the confirm notice. It takes the spinner's id (4731), so posting it replaces the
     * spinner, is not ongoing, and its tap opens [UpdateConfirmActivity], which asks the call gate before it shows the system dialog.
     * Returns false when nothing was posted (no notification permission); the caller says so.
     */
    fun showConfirm(context: Context, confirm: Intent, sessionId: Int): Boolean {
        if (!PermissionChecks.hasNotificationPermission(context)) return false
        val tap = PendingIntent.getActivity(
            context, sessionId, confirmIntent(context, confirm, sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        post(
            context, PROGRESS_NOTIFICATION_ID,
            title = LocalizedContext.of(context).getString(R.string.update_confirm_notif_title),
            text = LocalizedContext.of(context).getString(R.string.update_confirm_notif_text),
            contentIntent = tap
        )
        return true
    }

    /** The intent the confirm notice's tap carries: our own trampoline, holding the system installer's intent and the session id. */
    internal fun confirmIntent(context: Context, confirm: Intent, sessionId: Int): Intent =
        Intent(context, UpdateConfirmActivity::class.java)
            .putExtra(UpdateConfirmActivity.EXTRA_CONFIRM, confirm)
            .putExtra(UpdateConfirmActivity.EXTRA_SESSION_ID, sessionId)

    fun cancelProgress(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java).cancel(PROGRESS_NOTIFICATION_ID)
        }
    }

    /** Install confirmed (fires from MY_PACKAGE_REPLACED after a successful update). */
    fun showUpdateSuccess(context: Context, versionName: String) {
        cancelAvailable(context)
        cancelProgress(context)
        post(
            context, RESULT_NOTIFICATION_ID,
            title = LocalizedContext.of(context).getString(R.string.update_notif_success_title),
            text = LocalizedContext.of(context).getString(R.string.update_notif_success_text, versionName)
        )
    }

    /** Install failed — offers the GitHub releases page as a manual way out. */
    fun showUpdateFailure(context: Context, reason: String) {
        cancelProgress(context)
        val openReleases = PendingIntent.getActivity(
            context, 1,
            Intent(Intent.ACTION_VIEW, Uri.parse(GitHubReleases.RELEASES_PAGE_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        post(
            context, RESULT_NOTIFICATION_ID,
            title = LocalizedContext.of(context).getString(R.string.update_notif_failure_title),
            text = reason,
            contentIntent = openReleases
        )
    }

    fun cancelAvailable(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java).cancel(AVAILABLE_NOTIFICATION_ID)
        }
    }

    private fun post(
        context: Context,
        id: Int,
        title: String,
        text: String,
        contentIntent: PendingIntent? = null
    ) {
        if (!PermissionChecks.hasNotificationPermission(context)) return
        createChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .apply { contentIntent?.let { setContentIntent(it) } }
            .build()
        runCatching {
            context.getSystemService(NotificationManager::class.java).notify(id, notification)
        }
    }

    private fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            LocalizedContext.of(context).getString(R.string.update_notif_channel),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setShowBadge(false)
            setSound(null, null)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}
