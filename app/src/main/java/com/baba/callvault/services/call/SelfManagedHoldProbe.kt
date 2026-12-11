/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.Context
import android.media.AudioManager
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.CallCandidatesAnswer
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The OFFHOOK-time read behind [SelfManagedHold] (G03 design §5.4, N2-059): LOGGING ONLY. The phone-call recording has already
 * started when this runs, off the main thread and after the start was handed on, so nothing here can delay or change a call. The
 * only effect is the always-on line `self-managed call: would hold`, for device run D7 to read.
 */
internal object SelfManagedHoldProbe {

    /** The cap on the one recorder read. TIMEOUT MEANING: the capture is UNREAD, which decides START (no line). */
    const val READ_CAP_MS = 1_000L

    /** Telecom's answer ([managedCall]: null = unreadable) and the audio [mode], as the table's words. */
    fun telecomOf(managedCall: Boolean?): SelfManagedHold.Telecom = when (managedCall) {
        null -> SelfManagedHold.Telecom.UNREAD
        true -> SelfManagedHold.Telecom.MANAGED_CALL_UP
        false -> SelfManagedHold.Telecom.NO_MANAGED_CALL
    }

    fun modeOf(audioMode: Int?): SelfManagedHold.Mode = when (audioMode) {
        null -> SelfManagedHold.Mode.UNREAD
        AudioManager.MODE_IN_COMMUNICATION -> SelfManagedHold.Mode.IN_COMMUNICATION
        else -> SelfManagedHold.Mode.IN_CALL_OR_NORMAL
    }

    /** An app uid's call-voice capture: READ and a VC capture among them is LIVE; READ without one, or EMPTY, is ABSENT; anything else UNREAD. */
    fun captureOf(answer: CallCandidatesAnswer.Parsed): SelfManagedHold.AppVoiceCapture = when (answer.capState) {
        CallCandidatesAnswer.State.READ -> if (answer.caps.any { it.isVoiceComm }) SelfManagedHold.AppVoiceCapture.LIVE else SelfManagedHold.AppVoiceCapture.ABSENT
        CallCandidatesAnswer.State.EMPTY -> SelfManagedHold.AppVoiceCapture.ABSENT
        CallCandidatesAnswer.State.UNREAD, CallCandidatesAnswer.State.NOT_READ -> SelfManagedHold.AppVoiceCapture.UNREAD
    }

    /**
     * Says `would hold` when the three signals agree. [managedCall] and [audioMode] were read by the caller at the OFFHOOK; the
     * capture is read here, off the main thread, from the recorder's own configurations (the app cannot read other apps' uids).
     * Only a call with app-call recording OFF reaches here (the caller checks).
     */
    /** Whether the two cheap signals leave a hold possible at all; when not, no recorder read is made and nothing is launched. */
    internal fun couldHold(managedCall: Boolean?, audioMode: Int?): Boolean =
        SelfManagedHold.decide(telecomOf(managedCall), modeOf(audioMode), SelfManagedHold.AppVoiceCapture.LIVE) == SelfManagedHold.Decision.HOLD

    /** The verdict of the three signals; the capture is read ([readCapture]) only when the other two leave a hold possible. */
    internal fun verdict(managedCall: Boolean?, audioMode: Int?, readCapture: () -> SelfManagedHold.AppVoiceCapture): SelfManagedHold.Decision {
        if (!couldHold(managedCall, audioMode)) return SelfManagedHold.Decision.START
        return SelfManagedHold.decide(telecomOf(managedCall), modeOf(audioMode), readCapture())
    }

    fun noteAtOffhook(context: Context, scope: CoroutineScope, managedCall: Boolean?, audioMode: Int?) {
        if (!couldHold(managedCall, audioMode)) return
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            note(app, verdict(managedCall, audioMode) { readCapture(RecorderConnection.service) })
        }
    }

    internal fun readCapture(service: IRecorderService?): SelfManagedHold.AppVoiceCapture {
        if (service == null) return SelfManagedHold.AppVoiceCapture.UNREAD
        val answer = when (val r = BoundedCall.run(BoundedName.SELF_MANAGED_READ, READ_CAP_MS) { service.voipCallCandidates(IntArray(0), false) }) {
            is BoundedResult.Done -> r.value
            else -> null
        }
        return captureOf(CallCandidatesAnswer.parse(answer))
    }

    private fun note(context: Context, decision: SelfManagedHold.Decision) {
        if (decision != SelfManagedHold.Decision.HOLD) return
        CallEndLog.record(context, SafeLine.of(CallLines.FGS_SELF_MANAGED_WOULD_HOLD))
    }
}
