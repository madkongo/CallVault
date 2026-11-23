/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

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
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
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
    const val ACTION_ATTACH = "com.baba.callvault.action.FORGOTTEN_ATTACH"
    private const val SCHEME = "callvault-attach"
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
        val attach = PendingIntent.getBroadcast(
            context,
            idFor(m.forgotten.key),
            Intent(context, ForgottenAttachReceiver::class.java).setAction(ACTION_ATTACH)
                .setData(Uri.fromParts(SCHEME, m.forgotten.key, m.to.name)),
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
            .addAction(0, context.getString(R.string.forgotten_attach_action), attach)
            .build()
        return notify(context, idFor(m.forgotten.key), notification)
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

/** Attach tapped on the offer. Not exported: only our own notification sends it. */
class ForgottenAttachReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ForgottenAttachNotifier.ACTION_ATTACH) return
        val data = intent.data ?: return
        val key = data.schemeSpecificPart ?: return
        val to = data.fragment ?: return
        val app = context.applicationContext
        // Off the broadcast thread.
        val request = OneTimeWorkRequestBuilder<ForgottenAttachWorker>()
            .setInputData(workDataOf(ForgottenAttachWorker.KEY_KEY to key, ForgottenAttachWorker.KEY_TO to to))
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork("cv_forgotten_attach:$key", ExistingWorkPolicy.KEEP, request)
        ForgottenAttachNotifier.cancel(app, key)
    }
}

class ForgottenAttachWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val key = inputData.getString(KEY_KEY) ?: return Result.success()
        val to = inputData.getString(KEY_TO) ?: return Result.success()
        ForgottenRecordings.attach(applicationContext, key, to)
        return Result.success()
    }

    companion object {
        const val KEY_KEY = "key"
        const val KEY_TO = "to"
    }
}
