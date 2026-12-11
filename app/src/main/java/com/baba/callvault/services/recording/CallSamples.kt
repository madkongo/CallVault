/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.AppCallMissWatch.Evidence

/**
 * BabApps #554 (c) C1/C2: call-evidence samples across a call, for the not-ready app-call miss. The same verdicts as
 * [AppCallMissWatch.Evidence] (#29 stays fixed: missing evidence is never "clean", and never a claim either).
 *
 * SEEN needs a call-only capture in [minConsecutive] consecutive samples while the mode is IN_COMMUNICATION: a raise-to-ear voice
 * note (one short capture) does not pass. A sample whose mode is not IN_COMMUNICATION breaks the run. Immutable: [with] returns a copy.
 */
data class CallSamples(
    val run: Int = 0,
    val bestRun: Int = 0,
    val unreadable: Boolean = false,
    val taken: Int = 0,
    val lastAtMs: Long? = null,
    val maxGapMs: Long = 0L,
) {
    /** One read at [atMs]: [sources] null = unreadable; [inCommunication] null = the mode could not be read (counts as unreadable). */
    fun with(sources: List<Int>?, inCommunication: Boolean?, atMs: Long, sinceMs: Long): CallSamples {
        val readable = sources != null && inCommunication != null
        val hit = readable && inCommunication == true && CallEvidence.corroboratesCall(sources)
        val nextRun = if (hit) run + 1 else 0
        return copy(
            run = nextRun,
            bestRun = maxOf(bestRun, nextRun),
            unreadable = unreadable || !readable,
            taken = taken + 1,
            lastAtMs = atMs,
            maxGapMs = maxOf(maxGapMs, atMs - (lastAtMs ?: sinceMs)),
        )
    }

    fun summary(endMs: Long, minConsecutive: Int = MIN_CONSECUTIVE, maxGapAllowedMs: Long = MAX_GAP_MS): Evidence {
        val gap = maxOf(maxGapMs, lastAtMs?.let { endMs - it } ?: 0L)
        return when {
            bestRun >= minConsecutive -> Evidence.SEEN
            unreadable || taken == 0 -> Evidence.UNREADABLE
            gap > maxGapAllowedMs -> Evidence.INCOMPLETE
            else -> Evidence.NONE
        }
    }

    companion object {
        /** ≥2 consecutive 5 s samples (≥10 s) of a call-only capture (design C2). */
        const val MIN_CONSECUTIVE = 2

        /** The endprobe heartbeat's pace ([VoipCallDetector.PROBE_HEARTBEAT_MS]) x 2.5: longer without a read is a hole. */
        const val MAX_GAP_MS = 12_500L
    }
}
