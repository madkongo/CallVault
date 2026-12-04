/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.baba.callvault.ProcessScope
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import kotlinx.coroutines.launch

/**
 * Receives PackageInstaller session status for [UpdateInstaller.installViaPackageInstaller].
 *
 * STATUS_PENDING_USER_ACTION never shows the system dialog while a call is up (#150, W3-G17 2.4): it posts the "tap to finish"
 * notice and, when the call gate reads free, also tries today's direct launch. SUCCESS is NOT handled here (the process is
 * killed during the replacement — [UpdatePackageReplacedReceiver] reports it); failures clear the pending state and post the
 * failure notification, except the failure of a session we abandoned ourselves ([AbandonedSessions]).
 */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != UpdateInstaller.ACTION_INSTALL_STATUS) return
        val app = context.applicationContext
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, NO_SESSION)
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                // The gate read is binder work: off the main looper, inside the broadcast's budget.
                val pending = goAsync()
                ProcessScope.scope.launch {
                    try {
                        val verdict = UpdateCallGate.readBounded(app, BoundedName.UPDATE_CONFIRM, UpdateCallGate.BOUND_MS)
                        onPendingUserAction(app, confirm, sessionId, verdict)
                    } finally {
                        pending?.finish()
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Normally unreachable (process dies on replacement); harmless if it does arrive —
                // MY_PACKAGE_REPLACED owns the success notification.
                UpdateConfirmWatch.disarm()
                AppLogger.i(TAG, "Install session reported success")
            }
            else -> onFailureStatus(app, status, sessionId)
        }
    }

    companion object {
        private const val TAG = "CV:UpdateInstallRecv"
        internal const val NO_SESSION = -1

        /**
         * The §2.4 table. [verdict] is the call gate's read; the notice is posted in every row that has a confirm intent, and the
         * dialog is launched only when the read is FREE.
         */
        internal fun onPendingUserAction(context: Context, confirm: Intent?, sessionId: Int, verdict: UpdateCallGate.Verdict) {
            val preferences = AppPreferences(context)
            if (confirm == null) {
                if (sessionId != NO_SESSION) {
                    UpdateInstaller.abandon(context, context.packageManager.packageInstaller, sessionId, AbandonPlace.SESSION_API) { CallEndLog.record(context, it) }
                }
                preferences.setPendingUpdateTag(null)
                UpdateNotifications.showUpdateFailure(context, context.getString(R.string.update_notif_failure_install_text))
                CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_CONFIRM_MISSING, Arg.flag(sessionId != NO_SESSION)))
                return
            }
            if (!UpdateNotifications.showConfirm(context, confirm, sessionId)) {
                CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_CONFIRM_NO_NOTICE_PERMISSION))
            }
            when (verdict) {
                UpdateCallGate.Verdict.FREE -> {
                    CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_CONFIRM_WAITING))
                    // Today's direct launch; Android 10+ may block it from the background with no exception, and then the notice is the way in.
                    runCatching { context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onSuccess { if (sessionId != NO_SESSION) UpdateConfirmWatch.arm(context, sessionId) }
                        .onFailure { CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_CONFIRM_OPEN_FAILED, Arg.cls(it))) }
                }
                UpdateCallGate.Verdict.UP -> CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_CONFIRM_HELD_CALL))
                UpdateCallGate.Verdict.UNKNOWN -> CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_CONFIRM_HELD_UNKNOWN))
            }
        }

        /** A failed or cancelled session: clear the pending state and tell the user, unless a call ended it on purpose. */
        internal fun onFailureStatus(context: Context, status: Int, sessionId: Int) {
            // A session WE abandoned on purpose (older confirm, replace recovery, open failure, a call): its abort is ours, so it
            // touches nothing of the current attempt (tag, spinner, watch) and says nothing. The watch's own abandon already
            // cleared its state when it ran.
            if (AbandonedSessions.consume(context, sessionId) || UpdateConfirmWatch.wasAbandonedForCall(sessionId)) {
                // Said in the log only (G17-A1): a real failure that was taken for our own abandon must still leave a line to find it by.
                CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_SESSION_OWN_ABANDON, Arg.status(status)))
                return
            }
            UpdateConfirmWatch.disarm()
            CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_SESSION_STATUS, Arg.status(status)))
            AppPreferences(context).setPendingUpdateTag(null)
            UpdateNotifications.showUpdateFailure(context, context.getString(R.string.update_notif_failure_install_text))
        }
    }
}
