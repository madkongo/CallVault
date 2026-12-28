/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.voip.VoipTelecomDeclared
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderApiLevel
import com.baba.callvault.server.VoipJudgeRead
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines

/**
 * The Telecom gate calibration from the mode path (BabApps #579 D25): one call's identity job, after its own read and in the same job (the
 * slot is never taken ahead of the identity read, addendum r7a L2), makes ONE fresh `voipJudgeRead` when the identified app declares
 * Telecom, this build is UNCALIBRATED and the recorder is new enough. Its answer is judged as [VoipTelGateTrust] evidence with the
 * identified app as the owner the read is about. It runs after the recording started, and only writes the gate keys: it never touches
 * the recording. TIMEOUT MEANING: no answer is no evidence. One instance per call.
 */
internal class VoipTelGateCalibration(
    private val trust: (Context) -> VoipTelGateTrust,
    private val record: (Context, SafeLine) -> Unit,
    private val declares: (Context, String) -> Boolean = { c, pkg -> VoipTelecomDeclared.declares(c.packageManager, pkg) },
    private val carrierUp: (Context) -> Boolean = { VoipTelephonyGate.managedCallInProgress(it) },
    private val appUid: (Context, String) -> Int? = { c, pkg -> runCatching { c.packageManager.getPackageUid(pkg, 0) }.getOrNull() },
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    /** The calibration read's word for the log. */
    enum class Word { IN, NONE, UNREAD, INELIGIBLE_OLD_HOST }

    private var ran = false

    /** Only after the mode-path identity action. Excluded owners must leave subsequent confirmation reads undelayed. */
    fun afterIdentityRead(context: Context, service: IRecorderService?, read: CallAppIdentity.Verdict) {
        if (ran || service == null || read.isSkipCandidate || read.modeBlockedPkg != null) return
        val pkg = read.identity.label?.pkg?.takeIf { read.identity.kind == CallAppIdentity.Kind.CONFIRMED } ?: return
        val gate = trust(context)
        if (gate.state() != VoipTelGateTrust.State.UNCALIBRATED || !declares(context, pkg)) return
        ran = true
        if (RecorderApiLevel.of(service) { record(context, it) } < VoipJudgeRead.SINCE_LEVEL) {
            record(context, SafeLine.of(VoipJudgeLines.DET_TEL_GATE_CAL_READ, Arg.code(Word.INELIGIBLE_OLD_HOST)))
            return
        }
        val answer = (BoundedCall.run(VoipIdentityReader.JOB_SLOT, VoipIdentityReader.READ_CAP_MS, slot = "calibration", log = { AppLogger.w(TAG, it.render()) }) {
            service.voipJudgeRead(VoipJudgeRead.TELECOM or VoipJudgeRead.TELECOM_FRESH)
        } as? BoundedResult.Done)?.value
        val fields = CallCandidatesAnswer.parse(answer).judge
        record(context, SafeLine.of(VoipJudgeLines.DET_TEL_GATE_CAL_READ, Arg.code(wordOf(fields.gate, answer != null))))
        if (answer == null) return
        gate.judge(fields, pkg, fresh = true, nowMs = nowMs(), appUid = { p -> appUid(context, p) }, carrierUp = carrierUp(context))
    }

    private fun wordOf(gate: CallCandidatesAnswer.Gate, answered: Boolean): Word = when {
        !answered -> Word.UNREAD
        gate == CallCandidatesAnswer.Gate.IN -> Word.IN
        gate == CallCandidatesAnswer.Gate.NONE -> Word.NONE
        else -> Word.UNREAD
    }

    companion object {
        private const val TAG = "CV:VoipTelGate"

        /** The production wiring: the process's one [VoipTelGateTrust], lines to the always-on call journal. */
        fun forCall(): VoipTelGateCalibration = VoipTelGateCalibration(
            trust = { c -> VoipTelGateTrust.get(c) { line -> com.baba.callvault.system.diagnostics.CallEndLog.record(c, line) } },
            record = { c, line -> com.baba.callvault.system.diagnostics.CallEndLog.record(c, line) },
        )
    }
}
