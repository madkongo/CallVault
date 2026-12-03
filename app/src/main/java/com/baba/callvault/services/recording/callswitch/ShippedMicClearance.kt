/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import android.os.Build

/** What the shipped gate reads (2.5.1's `WifiCallRoute.Inputs`, term for term). */
data class ShippedInputs(
    val managedCall: Boolean,
    /** Time since the carrier capture started. */
    val msSinceCaptureStart: Long,
    val modeInCommunication: Boolean,
    val voiceCommPlayerExists: Boolean,
    val inCallSeenFirst: Boolean,
    val appCallHeld: Boolean,
    /** The app-call recording SETTING (`isVoipRecordingEnabled()`, 2.5.1's voipArmed input), NOT the policy's armed state. */
    val appCallSettingOn: Boolean,
    val daemonConnected: Boolean,
    /** Both of the voice call's own channels (or its mono) were at exact zero for [SwitchThresholds.SHIPPED_MIC_NO_SIDE_MS] counted, from the mode flip. */
    val voiceCallHasNoSideFor1500ms: Boolean,
)

/** The term-by-term result, for the always-on `MIC_CLEARANCE(SHIPPED, ...)` line (a field report shows which term failed). */
data class ShippedClearance(val cleared: Boolean, val terms: List<Pair<String, Boolean>>)

/**
 * "Cleared by shipped behaviour" (design r1.1 §4.5 clearance row 2; coordinator decision R1-1: no regression for the #45 Fold2 case). It is 2.5.1's shipped
 * Samsung WIFI_CALL gate copied term for term, and it applies only when the voice call has NO near side either.
 *
 * THIS IS THE ONE CLASS THAT MAY READ THE MAKER (F1). `CallSourceRoute` and every other decision class read no `Build` at all (guard test). The maker is used
 * only as the shipped gate's own term, never as a trigger on its own: the NO_SIDE evidence is also required. There is no debug force input (2.5.1's bypass was
 * removed in 2.5.2; a guard test holds it gone). The row stays until the owner reports the #45 tester's far-party check.
 */
class ShippedMicClearance(private val isSamsung: () -> Boolean = { Build.MANUFACTURER.equals("samsung", ignoreCase = true) }) {
    fun evaluate(i: ShippedInputs): ShippedClearance {
        val terms = listOf(
            "managed" to i.managedCall,
            "window" to (i.msSinceCaptureStart <= SwitchThresholds.SHIPPED_MIC_WINDOW_MS),
            "inComm" to i.modeInCommunication,
            "playerOrInCallFirst" to (i.voiceCommPlayerExists || i.inCallSeenFirst),
            "notHeld" to !i.appCallHeld,
            "appCallSetting" to i.appCallSettingOn,
            "daemon" to i.daemonConnected,
            "samsung" to isSamsung(),
            "noSideProven" to i.voiceCallHasNoSideFor1500ms,
        )
        return ShippedClearance(terms.all { it.second }, terms)
    }
}
