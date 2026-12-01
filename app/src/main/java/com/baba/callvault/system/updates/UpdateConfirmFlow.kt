/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import com.baba.callvault.ProcessScope
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What [UpdateConfirmActivity] does after the tap (W3-G17 2.5), kept out of the activity so the activity itself holds no state or storage. */
internal object UpdateConfirmFlow {

    enum class Action { OPEN, HOLD }

    /** Only a read that says FREE shows the dialog; a call, or a read that failed, holds it. */
    fun decide(verdict: UpdateCallGate.Verdict): Action =
        if (verdict == UpdateCallGate.Verdict.FREE) Action.OPEN else Action.HOLD

    /** Reads the gate off the main looper, then hands the decision to [onMain]. */
    fun askGate(app: Context, onMain: (Action) -> Unit) {
        ProcessScope.scope.launch {
            val verdict = UpdateCallGate.readBounded(app, BoundedName.UPDATE_CONFIRM, UpdateCallGate.BOUND_MS)
            withContext(Dispatchers.Main) { onMain(decide(verdict)) }
        }
    }

    fun onExtrasMissing(context: Context) {
        AppPreferences(context).setPendingUpdateTag(null)
        UpdateNotifications.showUpdateFailure(context, context.getString(R.string.update_notif_failure_install_text))
        CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_CONFIRM_EXTRAS_MISSING))
    }

    /** The dialog could not open (ActivityNotFound, SecurityException): abandon the session and say so. */
    fun onOpenFailed(context: Context, sessionId: Int, failure: Throwable) {
        CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_CONFIRM_OPEN_FAILED, Arg.cls(failure)))
        if (sessionId != UpdateInstallReceiver.NO_SESSION) {
            UpdateInstaller.abandon(context, context.packageManager.packageInstaller, sessionId, AbandonPlace.SESSION_API) { CallEndLog.record(context, it) }
        }
        AppPreferences(context).setPendingUpdateTag(null)
        UpdateNotifications.showUpdateFailure(context, context.getString(R.string.update_notif_failure_install_text))
    }
}
