/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

/**
 * The evidence that hands a call to 2.5.1's shipped Samsung route while K3 (the gated microphone) is not built (G02-D3 r5 H4, coordinator decision 2026-12-04): VOICE_CALL has NO side at all,
 * both of its channels at exact zero for [SwitchThresholds.SHIPPED_MIC_NO_SIDE_MS]. The same evidence 2.5.1's clearance row names (`ShippedMicClearance`, term `noSideProven`).
 */
object ShippedRouteGate {
    /** [six] is `[all, any, near, farSelected, farVoiceCall, farSink]`: indexes 2 and 4 are VOICE_CALL's two channels, whichever of them is the user's. */
    fun noSideProven(six: LongArray): Boolean =
        six.size >= 6 && six[2] >= SwitchThresholds.SHIPPED_MIC_NO_SIDE_MS && six[4] >= SwitchThresholds.SHIPPED_MIC_NO_SIDE_MS

    /**
     * Coordinator decision 2026-12-04 (no regression, generalised): the new route never leaves a call worse off than 2.5.1. When the new route stands down or cannot act for this call, and
     * 2.5.1's gate applies (the caller checked that), the shipped route runs. Returns why the new route cannot act, null when it can (then it is the new route's call). [inputs] is the
     * route's last read, null when it never read; with nothing known and no proof of "no side" nothing is guessed (null).
     */
    fun standDownReason(inputs: RouteInputs?, six: LongArray): RouteReason? = when {
        // The user's own opt-out comes first, in EVERY case (r6 R2-M1): opted out means no mix and no microphone.
        inputs?.mix == MixAnswer.USER_OFF -> null
        noSideProven(six) -> RouteReason.SHIPPED_NO_SIDE
        inputs == null -> null
        inputs.near == NearKnowledge.UNKNOWN -> RouteReason.SHIPPED_NO_MAP
        inputs.near == NearKnowledge.RUNS_UNSUPPORTED -> RouteReason.SHIPPED_RUNS_UNSUPPORTED
        inputs.mix == MixAnswer.RECORDER_OLD || inputs.mix == MixAnswer.UNAVAILABLE || inputs.mix == MixAnswer.UNKNOWN -> RouteReason.SHIPPED_NEW_ROUTE_REFUSED
        else -> null
    }

    /**
     * The same question for a call switched on Telecom's Wi-Fi proof (BabApps #695). With no IN_CALL first and no player the new route never acts, so the shipped route keeps the call
     * (also when the new route has no read at all, as before); otherwise [standDownReason] decides. Null too when the new route already switched: the recorder is on the sink.
     */
    fun provenReason(inputs: RouteInputs?, six: LongArray): RouteReason? = when {
        inputs?.mix == MixAnswer.USER_OFF || inputs?.recorderFar == FarChoice.SINK -> null
        else -> standDownReason(inputs, six)
            ?: RouteReason.SHIPPED_NEW_ROUTE_REFUSED.takeIf { inputs == null || (!inputs.inCallSeenFirst && !inputs.voiceCommPlayerExists) }
    }
}
