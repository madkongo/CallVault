/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.system.health.blockedOrNull

/** What an ended app call knew about itself beyond its file (BabApps #432). */
data class AppCallEvidence(
    val levels: CaptureLevels?,
    val muteSpans: List<Span> = emptyList(),
    val micBlockedAtMs: List<Long> = emptyList(),
    val micAllowedAtMs: List<Long> = emptyList(),
    val micReads: Int = 0,
    val connection: Connection = Connection.Unknown,
    val finish: FinishState = FinishState.UNKNOWN,
    /** Elapsed-realtime when the call's capture ended: a reading is placed relative to it, and only if it was taken soon after. */
    val endedAtElapsedMs: Long = 0L,
    /** The end-of-call read, started at the stop; its result joins the verdict, never blocks publishing. */
    val micRead: EndMicRead? = null,
    /** The longer of the two sides' failed-read stretches the capture reported, in ms (§2d); 0 when none or an older recorder. */
    val readFaultMs: Long = 0L,
    /** The capture's loop died with an exception (BabApps #185, C38); read from the recorder's capture health. */
    val captureThreadDied: Boolean = false,
) {
    /**
     * This evidence with the Microphone-access reading taken after the call. [reading] is what the read returned, null when it failed or
     * was busy: that is NO reading (never an old cached state), and an unreadable dump counts as none either. Placed at [endMs], the
     * capture's end, whenever the read actually returned.
     */
    fun withMicReading(reading: com.baba.callvault.system.health.MicPrivacy.State?, endMs: Long, ageAfterEndMs: Long): AppCallEvidence {
        // A reading is stamped when it was TAKEN (capture end + its age), and one that came back more than MAX_AGE after the end is no
        // reading at all: a tile switched off after hang-up says nothing about the call.
        if (ageAfterEndMs > MAX_READ_AGE_AFTER_END_MS) return this
        val at = endMs + ageAfterEndMs.coerceAtLeast(0L)
        return when (reading.blockedOrNull()) {
            true -> copy(micBlockedAtMs = listOf(at), micReads = micReads + 1)
            false -> copy(micAllowedAtMs = listOf(at), micReads = micReads + 1)
            null -> this
        }
    }

    companion object {
        /** A Microphone-access reading taken later than this after the capture ended is not evidence about the call. */
        const val MAX_READ_AGE_AFTER_END_MS = EndMicRead.MAX_AGE_AFTER_END_MS
    }
}

/**
 * Turns an ended app call into the facts the one verdict reads (BabApps #432, round 2). Nothing is assumed: the level record the
 * capture sent (near on channel 0, far on channel 1), the Microphone-access reading, the call app's mute spells, the connection and
 * the finish all come from the call. A capture that sent no record leaves the near side unmeasured, so the call is Unverified, never Verified.
 */
object AppCallVerdict {
    fun facts(
        sizeBytes: Long, daemonDied: Boolean, farHeard: Boolean, e: AppCallEvidence,
        /** BabApps #500: the recorder connected after the call began, so the far side must be proven. */
        lateStart: Boolean = false,
        /** The recorder itself answered the far-side question (see [VoipFacts.farMeasured]). */
        farMeasured: Boolean = true,
    ): CallFacts = CallFacts(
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
        voip = VoipFacts(farHeard = farHeard, lateStart = lateStart, farMeasured = farMeasured),
        legacyLoudest = e.levels?.loudest ?: -1,
        legacyMillis = e.levels?.millis ?: 0L,
        offsetSource = "app-call",
        readFaultMs = e.readFaultMs,
        captureThreadDied = e.captureThreadDied,
        nearChannel = 0, // by construction: the app-call capture builds its stereo with the near party on the left
        nearSource = CallFacts.NEAR_CERTAIN,
    )
}
