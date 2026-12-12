/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

import com.baba.callvault.integrations.adb.SwitchLog
import android.content.Context
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.utils.safelog.templates.SwitchLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.integrations.adb.BoundedName

/** What the switch gate decided (W3-G05 §14.1). */
enum class GateResult(val passes: Boolean) {
    PASS(true),

    /** The host did not answer, but the phone POSITIVELY says no call is up (§14.1 row 4). */
    PASS_HOST_SILENT_PHONE_IDLE(true),
    REFUSED_CALL(false),
    REFUSED_UNKNOWN(false),
}

/**
 * "Can tearing down this recorder cut a capture?" (W3-G05 §2.2, as replaced by §14.1). Read by the switch before anything happens
 * and again inside the teardown, after every lock wait, right before the act (§14.1, H3).
 */
object ModeSwitchGate {

    /** The bound on the host's `isRecording()` (§15.2). A timeout is UNKNOWN, never "idle". */
    const val IS_RECORDING_CAP_MS = 1_500L

    /**
     * The §14.1 table, rows in order.
     * @param hostRecording true/false from the host; false also for no host or a dead binder; null = UNKNOWN (timed out, or threw
     *   on a binder that still pings).
     * @param callActive [CallActivity.isActive] (our notice, VoIP, audio mode, Telecom, managed calls, app-call ring).
     * @param phoneSaysCallUp [CallActivity.deviceCallStillUp]: false is the POSITIVE "no call"; null = none of its reads worked.
     */
    fun decide(hostRecording: Boolean?, callActive: Boolean, phoneSaysCallUp: Boolean?): GateResult = when {
        hostRecording == true -> GateResult.REFUSED_CALL
        hostRecording == false && callActive -> GateResult.REFUSED_CALL
        hostRecording == false -> GateResult.PASS
        !callActive && phoneSaysCallUp == false -> GateResult.PASS_HOST_SILENT_PHONE_IDLE
        else -> GateResult.REFUSED_UNKNOWN
    }

    /** The live read: [host]'s bounded answer first (the verdict's own read, Q30), then the phone's. */
    fun check(context: Context, host: IRecorderService?): GateResult {
        val recording = hostRecording(host)
        val callActive = runCatching { CallActivity.isActive(context) }.getOrDefault(true)
        val phone = if (recording == null) runCatching { CallActivity.deviceCallStillUp(context) }.getOrNull() else null
        val result = decide(recording, callActive, phone)
        if (result == GateResult.PASS_HOST_SILENT_PHONE_IDLE) {
            SwitchLog.line(context, SafeLine.of(SwitchLines.SW_GATE_PHONE_IDLE))
        }
        return result
    }

    /** false for no host or a dead binder; null when a live binder did not answer within [IS_RECORDING_CAP_MS] or threw. */
    internal fun hostRecording(host: IRecorderService?): Boolean? {
        if (host == null) return false
        if (!runCatching { host.asBinder().isBinderAlive }.getOrDefault(false)) return false
        return when (val r = BoundedCall.run(BoundedName.SWITCH_GATE_ISREC, IS_RECORDING_CAP_MS) { host.isRecording }) {
            is BoundedResult.Done -> r.value
            // A throw on a binder that has died since is "gone", not unknown.
            is BoundedResult.Threw -> if (runCatching { host.asBinder().isBinderAlive }.getOrDefault(false)) null else false
            else -> null
        }
    }
}
