/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.NotificationManager
import android.content.Context
import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.UnverifiedReason
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines

/**
 * Takes a route's folded not-recorded notice down when a LATER call proves the problem is gone (W3-G12 §4.1, "clearing"). Called right
 * after the outcome is recorded by the callers that know the route, never from inside the store. Only a Verified call clears everything;
 * an Unverified call whose only doubt is that nothing could be measured clears a NOT_RECORDED run (the call recorded), and keeps a
 * part-lost or unverified one. A call never clears the notice it raised itself.
 */
object NoticeClearing {

    /** True when the run was cleared. Never throws. */
    fun afterOutcome(context: Context, route: NoticeRoute, outcome: CallOutcome): Boolean = runCatching {
        if (route == NoticeRoute.NONE) return false
        val run = ErrorNoticeRuns.current(context, route) ?: return false
        if (run.callKey == CallKeys.current(route)) return false
        if (!clears(outcome, run.cause.severity)) return false
        context.getSystemService(NotificationManager::class.java).cancel(RecordingNotificationHelper.foldedTagOf(route), RecordingNotificationHelper.ERROR_NOTIFICATION_ID)
        ErrorNoticeRuns.clear(context, route)
        CallEndLog.decision(context, SafeLine.of(DecisionLines.NOTICE_CLEARED, Arg.code(route)))
        true
    }.getOrDefault(false)

    /** The §4.1 clearing table as a pure function. */
    fun clears(outcome: CallOutcome, runSeverity: NoticeSeverity): Boolean = when (outcome) {
        is CallOutcome.Verified -> true
        is CallOutcome.Unverified -> when (outcome.reason) {
            UnverifiedReason.NOT_MEASURED, UnverifiedReason.CONNECTION_UNKNOWN, UnverifiedReason.TRUNCATED, UnverifiedReason.GAP_RESUMED -> runSeverity == NoticeSeverity.NOT_RECORDED
            else -> false
        }
        is CallOutcome.Failed, is CallOutcome.NotConnected -> false
    }
}
