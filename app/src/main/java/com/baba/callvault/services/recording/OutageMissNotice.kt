/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrustLines
import java.text.DateFormat
import java.util.Date

/**
 * BabApps #554 C3: an app-call miss meets the outage notice (the recorder-down alert, id 4716, title "Calls are not being
 * recorded"). The outage's first event alerts: S-11 for a SEEN miss, S-15 for a possible one. Every later event updates the same
 * notice quietly with the running count (S-10, S-15), so a long outage still names each missed call (H-3). The ledger is marked
 * alerted only after the post was shown (sf H1).
 */
object OutageMissNotice {

    /** The words of the outage notice, from the ledger's state. Pure, so the tests read the exact text. */
    internal fun text(
        loc: Context,
        act: OutageNoticeLedger.Act,
        kind: OutageNoticeLedger.Kind,
        state: OutageNoticeLedger.State?,
        reason: String,
        time: (Long) -> String,
    ): String {
        val possibleLine = loc.getString(R.string.outage_calls_may_have_been_missed)
        if (act == OutageNoticeLedger.Act.ALERT) {
            return when (kind) {
                OutageNoticeLedger.Kind.SEEN -> loc.getString(R.string.outage_app_call_missed_text, time(state?.lastSeenAtMs ?: System.currentTimeMillis()), reason)
                OutageNoticeLedger.Kind.POSSIBLE -> "$possibleLine $reason"
                OutageNoticeLedger.Kind.R1 -> reason
            }
        }
        val lines = mutableListOf(reason)
        if ((state?.seen ?: 0) > 0) lines += loc.getString(R.string.outage_app_calls_missed, state!!.seen, time(state.lastSeenAtMs ?: 0L))
        if ((state?.possible ?: 0) > 0) lines += possibleLine
        return lines.joinToString("\n")
    }

    /**
     * After the miss's own gates passed (master switch, never recorded here: [VoipRecordingCoordinator.reportMissed]): post or update
     * the outage notice. Returns whether it was shown.
     */
    fun notify(context: Context, kind: OutageNoticeLedger.Kind): Boolean {
        val ledger = OutageNoticeLedger.orNull(context)
        val (act, state) = ledger?.record(kind) ?: (OutageNoticeLedger.Act.ALERT to null)
        val loc = LocalizedContext.of(context)
        val reason = runCatching { loc.getString(ReadinessNoticeText.downTextNow(context, ReadinessNoticeText.current(context, ready = false))) }
            .getOrElse { "" }
        val fmt = DateFormat.getTimeInstance(DateFormat.SHORT)
        val body = text(loc, act, kind, state, reason) { fmt.format(Date(it)) }.trim()
        val shown = runCatching { SilentFailureNotifier.post(
                context, id = SilentFailureNotifier.ID_RECORDER_UNAVAILABLE, title = loc.getString(R.string.notif_health_down_title), text = body,
                silent = act == OutageNoticeLedger.Act.FOLD,
            ) }.getOrDefault(false)
        if (shown && act == OutageNoticeLedger.Act.ALERT) {
            ledger?.markAlerted()
            RecorderDownState.alerted = true // Home never reads Ready under this alert (G07-B §3.3)
        }
        record(context, act, kind, state, shown)
        return shown
    }

    /**
     * Review R2-M2: the outage notice must never cost the miss report. A throw anywhere in [notify] (the ledger's prefs commit,
     * the text) is said always-on, kind and exception class only (no message: it may carry data), and [fallback] posts the plain
     * missed-call notice, so the miss is still told.
     */
    fun notifyOrFallback(kind: OutageNoticeLedger.Kind, notify: () -> Boolean, fallback: () -> Unit, say: (SafeLine) -> Unit) {
        val failure = runCatching { notify() }.exceptionOrNull() ?: return
        runCatching { say(SafeLine.of(TrustLines.OUTAGE_NOTICE_FAILED, Arg.code(kind), Arg.cls(failure))) }
        fallback()
    }

    /** The R1 three-minute alert asks first: when an app-call miss already alerted this outage, R1 folds (one notice per outage). */
    fun r1Folds(ledger: OutageNoticeLedger?): Boolean = ledger?.isAlerted() == true

    internal fun record(context: Context, act: OutageNoticeLedger.Act, kind: OutageNoticeLedger.Kind, state: OutageNoticeLedger.State?, shown: Boolean) {
        val line = SafeLine.of(
            TrustLines.OUTAGE_NOTICE, Arg.code(act), Arg.code(kind), Arg.count(state?.seen ?: 0), Arg.count(state?.possible ?: 0), Arg.flag(shown),
        )
        runCatching { CallEndLog.record(context, line) }
    }
}
