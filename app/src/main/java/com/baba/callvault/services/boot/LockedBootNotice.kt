/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.os.UserManager
import androidx.core.app.NotificationCompat
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext

/**
 * BabApps N2-019 (design W1-G04 §6): before the first unlock after a restart, the phone cannot start CallVault's recording (the key, the
 * preferences and Wireless debugging are all locked), so say so once, quietly, on the lock screen. A block, never a promise.
 *
 * The text follows the app's language through [LocalizedContext.ofSystem] (the system's per-app language, read-only) (see [post]).
 *
 * Runs in its own process ([PROCESS_SUFFIX], like the restart and copier processes: [com.baba.callvault.CallVaultApplication] starts nothing of
 * the app there) and reads NO credential-encrypted storage: the one flag it needs is in device-protected storage ([LockedBootMirror]) and the
 * text comes from resources. [BootReceiver] withdraws it at the unlock; [BootUnlockGap] counts the calls it could not record.
 */
class LockedBootNotice : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        val app = context.applicationContext
        // The wall time of this locked boot, kept for the count after the unlock (a clock that moved in between voids it).
        val outcome = try {
            LockedBootMirror.noteLockedBoot(app, System.currentTimeMillis() - SystemClock.elapsedRealtime())
            runCatching { LockedBootMirror.noteReceivedAtUptime(app, SystemClock.elapsedRealtime()) }
            if (LockedBootMirror.wanted(app)) {
                // BabApps #538: Android 14+ can deliver this broadcast AFTER the unlock (the OnePlus 12 did, ~7 s after the main process had started
                // and run both withdrawals), and nothing withdraws a notice posted later: "until you unlock" then stood next to "Ready". Posted only
                // while the phone really is locked, checked before AND after the post; an unreadable state counts as locked (the case it is for).
                val users = app.getSystemService(UserManager::class.java)
                LockedBootDecision.run(
                    isUnlocked = { users?.isUserUnlocked == true },
                    post = { post(app) },
                    withdraw = { cancel(app) },
                )
            } else LockedBootMirror.Outcome.FLAG_OFF
        } catch (e: SecurityException) {
            LockedBootMirror.Outcome.FAILED_SECURITY
        } catch (e: Exception) {
            LockedBootMirror.Outcome.FAILED_OTHER
        }
        // Nothing can be logged here: the always-on log lives in credential storage. What happened is kept in device-protected storage, and
        // [BootUnlockGap] says it after the unlock (BG_NOTICE_POSTED, or BG_NOTICE_NOT_POSTED with the outcome). A failed write of it is not hidden: it reads NOT_RUN.
        runCatching { LockedBootMirror.noteOutcome(app, outcome) }
    }

    private fun post(context: Context): LockedBootMirror.Outcome {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return LockedBootMirror.Outcome.NO_MANAGER
        // Without the notification permission the post is dropped silently: say so instead of claiming it was posted.
        if (!manager.areNotificationsEnabled()) return LockedBootMirror.Outcome.NOTIFICATIONS_OFF
        // The app's language where the phone can say it before the unlock: the system's per-app language only. Never the app's own
        // preferences (credential-encrypted, and this is a second process): [LocalizedContext.ofSystem] reads and writes none.
        val text = LocalizedContext.ofSystem(context)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, text.getString(R.string.notif_info_channel), NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(text.getString(R.string.g04e_notif_locked_title))
            .setContentText(text.getString(R.string.g04e_notif_locked_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.getString(R.string.g04e_notif_locked_text)))
            // Public: this notice is for the lock screen, where a private one reads "contents hidden". Generic text, no name or number.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(false).setAutoCancel(false).setOnlyAlertOnce(true).setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        manager.notify(ID, notification)
        return LockedBootMirror.Outcome.POSTED
    }

    companion object {
        /** AIDL-SLOTS.md: 4742, the locked-boot notice (G07-C's id, used here first). */
        const val ID = 4742

        /** The same quiet channel the info notices use ([com.baba.callvault.system.health.SilentFailureNotifier]). */
        internal const val CHANNEL_ID = "health_info"

        /** The process the receiver runs in; the application class returns early there. */
        const val PROCESS_SUFFIX = ":lockedboot"

        fun isLockedBootProcess(processName: String?): Boolean = processName?.endsWith(PROCESS_SUFFIX) == true

        /** Withdraws the notice (at the unlock, and at every main-process start). */
        fun cancel(context: Context) {
            runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(ID) }
        }

    }
}
