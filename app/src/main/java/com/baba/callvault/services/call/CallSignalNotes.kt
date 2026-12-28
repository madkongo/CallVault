/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.Context
import android.telephony.TelephonyManager
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SessionLines

/**
 * Two things about a call that no decision line says (BabApps #701): a second call that rings during it is never judged on its own, and a call may end before
 * anything was decided. Fed every phone state on the main thread, in order; it only writes lines.
 */
internal class CallSignalNotes(private val context: Context, private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) {
    private var firstSignalAt: Long? = null
    private var offhook = false
    private var ringOpen = false
    private var secondCalls = 0

    /** [decided]: this call has its decision line. At IDLE it is read before the session is cleared. */
    fun onState(state: Int, decided: Boolean) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> if (offhook) secondRing(decided) else noteSignal()
            TelephonyManager.CALL_STATE_OFFHOOK -> { noteSignal(); offhook = true; ringOpen = false }
            else -> {
                firstSignalAt?.takeIf { !decided }?.let { endedUndecided(clock() - it) }
                firstSignalAt = null; offhook = false; ringOpen = false; secondCalls = 0
            }
        }
    }

    private fun noteSignal() { if (firstSignalAt == null) firstSignalAt = clock() }

    /** One line per ringing call: its ring may be broadcast twice, without and with the number. */
    private fun secondRing(decided: Boolean) {
        if (ringOpen) return
        ringOpen = true
        if (++secondCalls <= MAX_SECOND_CALLS) CallEndLog.decision(context, SafeLine.of(SessionLines.SECOND_CALL_NOT_JUDGED, Arg.flag(decided)))
    }

    /** A ring nobody answered is an ordinary missed call: only the shared file. */
    private fun endedUndecided(afterMs: Long) {
        val line = SafeLine.of(SessionLines.ENDED_BEFORE_DECISION, Arg.flag(offhook), Arg.ms(afterMs))
        if (offhook) CallEndLog.decision(context, line) else CallEndLog.record(context, line)
    }

    companion object { const val MAX_SECOND_CALLS = 5 }
}

/** What the wait for the answer ([AnswerWait]) had read when the call ended, for its "unanswered" line. */
internal class AnswerTrail(private val startedAt: Long) {
    @Volatile var lastState: Int? = null
    @Volatile var polls: Int = 0

    fun unansweredLine(nowMs: Long): SafeLine = SafeLine.of(
        SessionLines.OUTCOME_UNANSWERED_ENDED, Arg.line(lastState?.let { SafeLine.of(SessionLines.PRECISE_STATE, Arg.status(it)) } ?: SafeLine.of(SessionLines.WORD_NULL)), Arg.count(polls), Arg.ms(nowMs - startedAt),
    )
}
