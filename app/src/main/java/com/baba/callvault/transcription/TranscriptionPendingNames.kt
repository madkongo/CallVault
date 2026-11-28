/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.AfterCallPending
import com.baba.callvault.utils.runCatchingSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The real [AfterCallPending] (G16-C's seam, bound by G10-F at app start; brief correction 2): the names a Drive-only move (T4) must
 * not take the device copy from, because a transcription still needs to decode it. Every queued, running or parked transcription
 * counts, of ANY kind (after-call, tap, sweep): none of them downloads from Drive (G10 §7.5).
 *
 * | Source | Gives |
 * |---|---|
 * | live `cv_transcription_run` work with a name tag (after-call, tap, a parked rebuild) | that name |
 * | live name-less sweep work (the nightly sweep, its retry, the queue drain), or a parked queue drain | every row the sweep may still pick: no DONE or FAILED transcript, not deleted by the user |
 * | a parked run ([TranscriptionParking]) with a name | that name |
 * | every name above | plus the names it was renamed to ([RenameForwarding]) |
 *
 * Unknown is null, never an empty set (T4 then keeps every copy): WorkManager unread, live untagged 2.5.1 work other than the
 * periodic sweep (it may be for any name, §3.10), a tagged run without a name, the parking or forwarding file unreadable, or the
 * transcript states unreadable when a sweep is live. Summaries are not sources: they read the transcript, not the audio. Each
 * unknown writes one always-on line (no names).
 *
 * Cost per call (once per Drive sweep, never on a call path): one bounded WorkManager read (5 s), two small prefs files, and with
 * a sweep live three indexed transcript queries. On IO.
 */
internal object TranscriptionPendingNames : AfterCallPending {

    override suspend fun names(context: Context, rows: List<RecordingEntry>, now: Long): Set<String>? =
        withContext(Dispatchers.IO) { read(context, rows) }

    private suspend fun read(context: Context, rows: List<RecordingEntry>): Set<String>? {
        val work = TranscriptionWorkList.byTag(context, TranscriptionScheduler.TAG_RUN) ?: return unknown(context, "the work list was unread")
        val named = HashSet<String>()
        var sweepLive = false
        for (info in work) {
            if (info.state.isFinished) continue
            val request = TranscriptionTags.parse(info.tags)
            when {
                request.name != null -> named += request.name
                request.kind == TranscriptionTags.Kind.SWEEP -> sweepLive = true
                // 2.5.1's periodic sweep, kept by an unchanged schedule: a name-less drain like today's (as LegacyTranscriptionWork reads it).
                !request.isTagged && TranscriptionScheduler.TAG_PERIODIC in info.tags -> sweepLive = true
                !request.isTagged -> return unknown(context, "untagged work from an older version is queued")
                else -> return unknown(context, "a queued run names no recording")
            }
        }
        val parked = runCatchingSuspend { TranscriptionParking.all(context) }.getOrNull() ?: return unknown(context, "the parked runs were unread")
        for (held in parked) {
            val name = held.displayName
            if (name != null) named += name else sweepLive = true
        }
        if (sweepLive) named += sweepCandidates(context, rows) ?: return unknown(context, "the transcript states were unread")
        return RenameForwarding.withForwardedNames(context, named) ?: unknown(context, "the rename forwarding was unread")
    }

    /** The [rows] a name-less sweep may still transcribe ([TranscriptionQueue.pending]'s states); null when they cannot be read. */
    private suspend fun sweepCandidates(context: Context, rows: List<RecordingEntry>): Set<String>? {
        val names = rows.mapTo(HashSet()) { it.displayName }
        if (!TranscriptDatabase.exists(context)) return names
        return runCatchingSuspend {
            val db = TranscriptDatabase.get(context)
            val settled = db.transcriptDao().displayNamesWithState(TranscriptState.DONE) +
                db.transcriptDao().displayNamesWithState(TranscriptState.FAILED) +
                db.textDeleteDao().allUserDeleted()
            names - settled.toSet()
        }.getOrNull()
    }

    private fun unknown(context: Context, why: String): Set<String>? {
        CallEndLog.record(context, "drive move: pending transcriptions unknown ($why); every device copy kept")
        return null
    }
}
