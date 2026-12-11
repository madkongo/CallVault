/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.server.CallPhase
import com.baba.callvault.server.HandoverRefusal
import com.baba.callvault.server.SideloadHandoverRunner
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SwitchLines

/** The closed, typed always-on lines of the sideload hand-over (W5 G04-D2 §2.13): codes only, no path, no nonce, no name. */
internal object HandoverLog {

    enum class AnswerKind { NO_ANSWER, UNSUPPORTED, REFUSED, STARTED, START_UNCONFIRMED }

    fun lineOf(e: SideloadHandoverRunner.Event): SafeLine = when (e) {
        is SideloadHandoverRunner.Event.Skip -> e.reading?.let {
            SafeLine.of(SwitchLines.HO_SKIP_PHASE, Arg.code(e.code), Arg.code(it.phase), Arg.code(it.basis))
        } ?: SafeLine.of(SwitchLines.HO_SKIP, Arg.code(e.code))
        SideloadHandoverRunner.Event.Asked -> SafeLine.of(SwitchLines.HO_ASKED)
        is SideloadHandoverRunner.Event.Answered -> when (val a = e.answer) {
            SideloadHandoverRunner.Answer.NoAnswer -> SafeLine.of(SwitchLines.HO_ANSWER, Arg.code(AnswerKind.NO_ANSWER))
            SideloadHandoverRunner.Answer.Unsupported -> SafeLine.of(SwitchLines.HO_ANSWER, Arg.code(AnswerKind.UNSUPPORTED))
            SideloadHandoverRunner.Answer.Started -> SafeLine.of(SwitchLines.HO_ANSWER, Arg.code(AnswerKind.STARTED))
            SideloadHandoverRunner.Answer.StartUnconfirmed -> SafeLine.of(SwitchLines.HO_ANSWER, Arg.code(AnswerKind.START_UNCONFIRMED))
            is SideloadHandoverRunner.Answer.Refused ->
                a.code?.let { SafeLine.of(SwitchLines.HO_REFUSED_CODE, Arg.code(it)) } ?: SafeLine.of(SwitchLines.HO_ANSWER, Arg.code(AnswerKind.REFUSED))
        }
        is SideloadHandoverRunner.Event.Done -> SafeLine.of(SwitchLines.HO_DONE, Arg.code(e.outcome))
        SideloadHandoverRunner.Event.GaveUp -> SafeLine.of(SwitchLines.HO_GAVE_UP)
        SideloadHandoverRunner.Event.PhaseUnreadable -> SafeLine.of(SwitchLines.HO_PHASE_NO_PHONE_PERMISSION)
        is SideloadHandoverRunner.Event.Child -> SafeLine.of(SwitchLines.HO_CHILD, Arg.code(e.state))
        SideloadHandoverRunner.Event.Stayed -> SafeLine.of(SwitchLines.HO_STAYED)
        is SideloadHandoverRunner.Event.HandleLost -> SafeLine.of(SwitchLines.HO_HANDLE_LOST, Arg.code(e.at))
        is SideloadHandoverRunner.Event.LateStart ->
            e.ms?.let { SafeLine.of(SwitchLines.HO_LATE_START, Arg.ms(it)) } ?: SafeLine.of(SwitchLines.HO_LATE_START_UNKNOWN)
    }

    /** Every phase decision with every input value: which signal made it (G04-D2 fix r1). */
    fun phaseLine(s: CallPhase.Signals, r: CallPhase.Reading): SafeLine = SafeLine.of(
        SwitchLines.HO_PHASE, Arg.code(r.phase), Arg.code(r.basis), Arg.flag(s.phonePermissionGranted), Arg.code(s.telephony),
        Arg.code(CallPhase.tri(s.telecomInCall)), Arg.code(CallPhase.tri(s.managedCall)), Arg.code(s.audio), Arg.flag(s.voipRecording),
        Arg.flag(s.appRinging), Arg.flag(s.appAnsweredFresh), Arg.flag(s.appCallHeld), Arg.flag(s.recordingNoticeHeld), Arg.flag(s.carrierOffhookSeen), Arg.flag(s.voiceCommPlayback),
    )

    /** A typed line from the stale calls (a give-up, a refusal because an earlier call hangs): the app-side sink, so the daemon-side wiring calls none. */
    fun recordLine(context: Context, line: SafeLine) {
        CallEndLog.record(context, line)
    }

    fun record(context: Context, e: SideloadHandoverRunner.Event) {
        CallEndLog.record(context, lineOf(e))
    }
}
