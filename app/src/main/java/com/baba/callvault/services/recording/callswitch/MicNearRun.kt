/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

/** What the microphone run needs from the recorder (each call bounded by its owner). */
interface MicNearPorts {
    /** Releases the voice call's capture (it records nothing in this case). */
    fun releaseVoiceCall()

    /** The H3 proof that the old input is gone: true proven; false or null unproven. */
    fun proveReleased(): Boolean?

    /** Another capture that is active, not privacy-sensitive, and would be silenced by ours; null = unreadable. */
    fun otherClientWouldBeMuted(): Boolean?

    fun openMic(): Boolean

    /** About 1 s after the open: was another client silenced by our open? null = unreadable. */
    fun anotherClientSilencedAfterOpen(): Boolean?
    fun releaseMic()

    /** Clears this build's K3 mark (the maintainer's device clearance). */
    fun clearBuildMark()
}

sealed class MicNearOutcome {
    object Opened : MicNearOutcome()
    class Declared(val reason: RouteReason, val micOpens: Int) : MicNearOutcome()
}

/**
 * K3, the gated microphone for the user's side (design r1.1 §4.5). Every refusal is loud and typed; a microphone is opened only when ALL hold: the build is
 * cleared (the device check, or the shipped behaviour), the old input is PROVEN released (H3: unproven opens nothing), and no other client would be muted.
 * After the open, a silenced client releases the microphone at once and clears the build's mark (`MIX_WOULD_MUTE_USER`). An unreadable answer is harmful.
 */
class MicNearRun(private val ports: MicNearPorts) {
    fun run(cleared: Boolean): MicNearOutcome {
        if (!cleared) return MicNearOutcome.Declared(RouteReason.NO_SIDE_NO_MIC, 0)
        ports.releaseVoiceCall()
        if (ports.proveReleased() != true) return MicNearOutcome.Declared(RouteReason.RELEASE_UNPROVEN, 0)
        if (ports.otherClientWouldBeMuted() != false) return MicNearOutcome.Declared(RouteReason.MIX_WOULD_MUTE_USER, 0)
        if (!ports.openMic()) return MicNearOutcome.Declared(RouteReason.NO_SIDE_NO_MIC, 1)
        if (ports.anotherClientSilencedAfterOpen() != false) {
            ports.releaseMic()
            ports.clearBuildMark()
            return MicNearOutcome.Declared(RouteReason.MIX_WOULD_MUTE_USER, 1)
        }
        return MicNearOutcome.Opened
    }
}
