/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.server.CaptureLevels

/** What an ended app call knew about itself beyond its file (BabApps #432). */
data class AppCallEvidence(
    val levels: CaptureLevels?,
    val muteSpans: List<Span> = emptyList(),
    val micBlockedAtMs: List<Long> = emptyList(),
    val micAllowedAtMs: List<Long> = emptyList(),
    val micReads: Int = 0,
    val connection: Connection = Connection.Unknown,
    val finish: FinishState = FinishState.UNKNOWN,
) {
    /**
     * This evidence with the Microphone-access reading taken after the call. [reading] is what the read returned, null when it failed or
     * was busy: that is NO reading (never an old cached state), and an unreadable dump counts as none either. Placed at [endMs], the
     * capture's end, whenever the read actually returned.
     */
    fun withMicReading(reading: com.baba.callvault.system.health.MicPrivacy.State?, endMs: Long): AppCallEvidence = when (reading) {
        com.baba.callvault.system.health.MicPrivacy.State.BLOCKED -> copy(micBlockedAtMs = listOf(endMs), micReads = micReads + 1)
        com.baba.callvault.system.health.MicPrivacy.State.ALLOWED -> copy(micAllowedAtMs = listOf(endMs), micReads = micReads + 1)
        else -> this
    }
}

/**
 * Turns an ended app call into the facts the one verdict reads (BabApps #432, round 2). Nothing is assumed: the level record the
 * capture sent (near on channel 0, far on channel 1), the Microphone-access reading, the call app's mute spells, the connection and
 * the finish all come from the call. A capture that sent no record leaves the near side unmeasured, so the call is Unverified, never Verified.
 */
object AppCallVerdict {
    fun facts(sizeBytes: Long, daemonDied: Boolean, farHeard: Boolean, e: AppCallEvidence): CallFacts = CallFacts(
        path = CapturePath.VOIP,
        finish = e.finish,
        sizeBytes = sizeBytes,
        daemonLost = daemonDied,
        track = e.levels?.track,
        connection = e.connection,
        muteSpans = e.muteSpans,
        micBlockedAtMs = e.micBlockedAtMs,
        micAllowedAtMs = e.micAllowedAtMs,
        micReads = e.micReads,
        voip = VoipFacts(farHeard = farHeard),
        legacyLoudest = e.levels?.loudest ?: -1,
        legacyMillis = e.levels?.millis ?: 0L,
        offsetSource = "app-call",
        nearChannel = 0, // by construction: the app-call capture builds its stereo with the near party on the left
    )
}
