/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.health.CallLogEntry

/**
 * Where the length reading of a 2.5.1 original comes from (G02-E2 brief, correction 3; design §3c.3.2, R3-3). Such a file has no
 * elapsed stamps, no journal and no catalog length, so the upper bound L is the latest end minus the earliest start of:
 *  - the call-log row of the call, when exactly ONE row fits the file name's time (more than one is AMBIGUOUS: nothing published);
 *  - the file name's time to the document's last-modified time.
 * Both only ever lengthen L, so each keeps it an upper bound. Pure.
 */
object OriginalReading {

    /** What the call log said about the call a 2.5.1 file was named after. */
    sealed interface CallMatch {
        /** No call log to read (no permission, a failed query), or no name time to match by: no call-log source. */
        data object Unreadable : CallMatch
        data object None : CallMatch
        data class Unique(val startMs: Long, val endMs: Long) : CallMatch
        /** More than one call fits: the reading is AMBIGUOUS. */
        data object Ambiguous : CallMatch
    }

    /** A call may ring this long before the recording started (record-from-answer), as the rescue's match allows. */
    const val MAX_RING_BEFORE_MS = 5 * 60_000L
    /** The name's time is cut to the second; a call-log start may sit this far after it. */
    const val NAME_SLACK_MS = 60_000L

    /** The call-log rows whose start fits [nameStartMs]: unique, none, or more than one (null [entries] = unreadable). */
    fun match(entries: List<CallLogEntry>?, nameStartMs: Long?): CallMatch {
        if (entries == null || nameStartMs == null) return CallMatch.Unreadable
        val fits = entries.filter { it.startedAt in (nameStartMs - MAX_RING_BEFORE_MS)..(nameStartMs + NAME_SLACK_MS) }
        return when (fits.size) {
            0 -> CallMatch.None
            1 -> fits.single().let { CallMatch.Unique(it.startedAt, it.startedAt + it.durationSeconds * 1_000L) }
            else -> CallMatch.Ambiguous
        }
    }

    /** How far back the call log is read for [nameStartMs]. */
    fun callLogSince(nameStartMs: Long): Long = nameStartMs - MAX_RING_BEFORE_MS - 1

    /** The reading's inputs for a 2.5.1 original; the rate decision itself is [RateFromReading.reading] + [RateFromReading.decide]. */
    fun inputs(
        call: CallMatch, nameStartMs: Long?, documentModifiedMs: Long?, clockChanged: Boolean,
        wallNowMs: Long, elapsedNowMs: Long, bootNow: Int?, journalBoot: Int? = null, journalLastStampMs: Long? = null,
    ): RateFromReading.Inputs = RateFromReading.Inputs(
        noteStartedElapsedMs = null, noteBootCount = null, noteStartedWallMs = null,
        journalBootCount = journalBoot, journalLastStampMs = journalLastStampMs,
        rawLastModifiedMs = documentModifiedMs,
        folderCallStartMs = (call as? CallMatch.Unique)?.startMs,
        folderCallEndMs = (call as? CallMatch.Unique)?.endMs,
        folderNameStartMs = nameStartMs,
        folderCallLogAmbiguous = call == CallMatch.Ambiguous,
        isFolderFile = true,
        wallNowMs = wallNowMs, elapsedNowMs = elapsedNowMs, bootNow = bootNow,
        clockChangedDuringCall = clockChanged,
    )
}
