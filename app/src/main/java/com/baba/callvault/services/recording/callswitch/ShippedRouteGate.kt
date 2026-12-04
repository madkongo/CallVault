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
}
