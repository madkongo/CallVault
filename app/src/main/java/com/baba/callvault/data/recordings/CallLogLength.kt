/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context

/**
 * The ONE rule for the call-log length a recording may take (G16-B round 2, M2), used by BOTH the list pass
 * ([RecordingsRepository.listRecordings]) and the duration backfill ([DurationBackfill.rowsToFill]). The list shows
 * `stored ?: forRow(...)` ([RecordingsRepository.preferredKnownSeconds]) and probes the file only when [DurationBackfill.needsProbe]
 * says so on the same two values.
 *
 * **G11-B's hook:** the carrier-only rule (an app call never takes a call-log length, G11 §3.2) is written HERE, and only here.
 */
internal object CallLogLength {

    /**
     * The call log's length for the recording [displayName] started at [startedAtMillis], or null: none matched, the call never
     * connected, or the recording is a merge, an app call or an import (the log knows only the first call of a merge, so its stored length is the only truth).
     */
    fun forRow(
        displayName: String,
        startedAtMillis: Long?,
        callLog: Map<Long, CallDurationLookup.CallMatch>,
        mergedNames: Set<String>,
    ): Long? {
        if (displayName in mergedNames) return null
        // An app call and an import are not in the call log; a carrier call that began within the matching window must not lend them its length (N2-086).
        if (!RecordingsRepository.isCarrierCall(displayName)) return null
        // #560 D3b: an app's word with no app-call mark may be an app call; a phone call's length is never lent to it.
        if (AppCallNames.looksLikeAppCall(displayName)) return null
        return startedAtMillis?.let { callLog[it]?.durationSeconds }
    }

    /** The start times worth asking the call log about: only carrier calls can be in it (N2-086). [rows] are (display name, start). */
    fun startsToAsk(rows: List<Pair<String, Long?>>): List<Long> =
        rows.mapNotNull { (name, start) -> start?.takeIf { RecordingsRepository.isCarrierCall(name) } }

    /** The call log for these start times, one query, for both paths (a test replaces it through [RecordingsRepository.callLogOverride]). */
    fun read(context: Context, startedAt: List<Long>): Map<Long, CallDurationLookup.CallMatch> =
        (RecordingsRepository.callLogOverride ?: CallDurationLookup::matchesFor)(context, startedAt)
}
