/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.utils.AppLogger
import android.content.Context
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.TranscribeAgainBackup
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptState

/**
 * Which recordings still need transcribing.
 *
 * The answer spans two databases — the recordings catalog and the transcripts store — which cannot be
 * joined in SQL, so it is composed here.
 *
 * The exclusions matter more than the inclusions. Transcribing costs roughly the call's own duration
 * in CPU, so a queue that keeps re-offering work that is finished, in flight, or hopeless would burn
 * a night of battery to achieve nothing.
 */
object TranscriptionQueue {

    private const val TAG = "CV:TranscriptionQueue"

    /** How many recordings one scheduled run will take on. */
    const val DEFAULT_LIMIT = 25

    /** Passed as the limit to mean "take the whole backlog". */
    const val NO_LIMIT = 0

    /**
     * Display names that should be transcribed, **oldest first** so a backlog drains in call order.
     *
     * A recording is offered when it has a local file to decode and either has no transcript row at
     * all or was left [TranscriptState.QUEUED] by an interrupted run.
     *
     * Deliberately excluded:
     * - [TranscriptState.DONE] — already transcribed.
     * - [TranscriptState.RUNNING] — in flight; offering it again would duplicate the work.
     * - [TranscriptState.FAILED] — a file that cannot be decoded fails identically every time, so a
     *   scheduled run must not retry it nightly forever. Only an explicit tap retries.
     * - No local copy — a Drive-only recording has nothing to decode. Queuing it would fail and then
     *   mark it FAILED, which would also hide it from a later run made after it syncs back down.
     * - Waiting for a keep-or-delete answer — transcribing a call the user may be about to delete
     *   spends its battery for nothing; Keep queues it the moment they answer.
     *
     * Length is not a reason: long calls are transcribed like any other (the limit was removed once
     * decoding became chunked).
     */
    suspend fun pending(
        context: Context,
        limit: Int = DEFAULT_LIMIT,
    ): List<String> {
        if (FreezeGate.holds(context, FrozenConsumer.TRANSCRIPTION_QUEUE)) return emptyList()
        // A superseded 2.5.1 original (G02-E2) is never transcribed: it does not play, and a FAILED row under its name would block
        // "Delete the unplayable original". Unknown means nothing is queued this run.
        val all = com.baba.callvault.data.recordings.SupersededOriginals.withoutOrNull(context, RecordingCatalog.all(context)) { it.displayName } ?: run {
            AppLogger.w(TAG, "pending: the superseded originals could not be read; nothing queued this run")
            return emptyList()
        }
        val held = AfterCallDecisions.pendingNames(context)
        val transcribable = all.filter { it.localUri != null && it.displayName !in held }
        if (transcribable.isEmpty()) {
            // "Nothing was transcribed" has several innocent explanations and one real bug, and they
            // are indistinguishable without this line: no recordings at all, or recordings that exist
            // only in Drive and so have nothing local to decode.
            AppLogger.i(TAG, "pending: nothing to do — ${all.size} recording(s), none with a local copy that is not awaiting keep-or-delete (${held.size} awaiting)")
            return emptyList()
        }

        val states = if (TranscriptDatabase.exists(context)) {
            TranscriptDatabase.get(context).transcriptDao()
                .allTranscripts()
                .associate { it.displayName to it.state }
        } else {
            emptyMap()
        }

        // #475: a transcript the user deleted is never picked again by the queue (the sweep, the drain); only a tap brings it back.
        // Unreadable: nothing is queued this run (never "none deleted").
        val userDeleted: Set<String> = if (!TranscriptDatabase.exists(context)) emptySet() else {
            runCatchingSuspend { TranscriptDatabase.get(context).textDeleteDao().allUserDeleted().toSet() }.getOrElse {
                CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_QUEUE_MARKS_UNREAD, Arg.cls(it)))
                return emptyList()
            }
        }
        val skippedDeleted = transcribable.count { it.displayName in userDeleted }
        if (skippedDeleted > 0) CallEndLog.record(context, SafeLine.of(LibraryLines.TRANSCRIPTION_QUEUE_SKIPPED_DELETED, Arg.count(skippedDeleted)))

        val eligible = transcribable.filter { entry ->
            if (entry.displayName in userDeleted) return@filter false
            when (states[entry.displayName]) {
                null, TranscriptState.QUEUED -> true
                TranscriptState.DONE, TranscriptState.RUNNING, TranscriptState.FAILED -> false
            }
        }

        val selected = eligible
            .sortedBy { it.lastModified }
            .let { if (limit <= NO_LIMIT) it else it.take(limit) }
            .map { it.displayName }

        // Counted by reason rather than listed by name: the answer to "why was my call not
        // transcribed?" is almost always a state the user cannot see, and a name-by-name dump of a
        // large library would bury it. FAILED and RUNNING are the two that surprise people — one is
        // never retried automatically, the other is invisible work or a stuck row.
        val skipped = transcribable.size - eligible.size
        if (skipped > 0 || selected.isNotEmpty()) {
            val byState = transcribable
                .filterNot { it.displayName in selected }
                .groupingBy { states[it.displayName]?.name ?: "NEW" }
                .eachCount()
                .entries.sortedBy { it.key }
                .joinToString { "${it.key}=${it.value}" }
            AppLogger.i(
                TAG,
                "pending: ${selected.size} queued of ${transcribable.size} local " +
                    "(limit=$limit); not queued: ${byState.ifEmpty { "none" }}"
            )
        }
        return selected
    }

    /**
     * Clears rows left [TranscriptState.RUNNING] or [TranscriptState.QUEUED] by work that is no longer
     * happening, decided per name ([StaleRowRelease], G10 §3.4).
     *
     * A worker that is cancelled — or killed outright — cannot be relied on to tidy up after itself:
     * whisper runs inside a blocking native call, so the interruption may never reach the Kotlin that
     * would reset the row. Observed on the OP12: after Stop the row sat on the busy spinner for ever,
     * untappable, while nothing was running; and the queue skips RUNNING, so an automatic sweep would
     * not have rescued it either.
     *
     * A row whose recording still has queued work, a live run or a parked run is NOT stale: after a kill WorkManager
     * restarts the persisted run in this same process while this cleanup runs, and restoring or clearing its row took a
     * "transcribe again" back to its old transcript just as the new one was about to be stored (C95). Work that names no
     * recording (2.5.1's, or the queue drain) may be for any of them and holds every row back, and so does a work list
     * that cannot be read: an unknown never releases (§0b Q5). A row still stuck once nothing is queued is released on
     * the next start or Stop.
     *
     * Called from the app process by whoever does the stopping, which is still alive to finish the job.
     *
     * @return how many rows were released.
     */
    suspend fun releaseStaleWork(context: Context): Int {
        if (!TranscriptDatabase.exists(context)) return 0

        val dao = TranscriptDatabase.get(context).transcriptDao()
        val stale = dao.displayNamesWithState(TranscriptState.RUNNING) +
            dao.displayNamesWithState(TranscriptState.QUEUED)
        if (stale.isEmpty()) return 0

        val decision = withContext(Dispatchers.IO) {
            StaleRowRelease.decide(
                stale = stale,
                work = TranscriptionWorkList.byTag(context, TranscriptionScheduler.TAG_RUN),
                liveNames = TranscriptionInFlight.names(),
                heldNames = runCatching { TranscriptionParking.all(context).mapNotNullTo(mutableSetOf()) { it.displayName } }.getOrNull(),
                forwardsTo = { RenameForwarding.withNamesForwardingTo(context, listOf(it)) },
            )
        }
        val release = when (decision) {
            is StaleRowRelease.Decision.KeepAll -> {
                if (decision.reason == "work list unread") CallEndLog.record(context, SafeLine.of(LibraryLines.STALE_ROWS_KEPT_WORK_LIST_UNREAD))
                AppLogger.i(TAG, "releaseStaleWork: ${stale.size} row(s) left alone (${decision.reason})")
                return 0
            }
            is StaleRowRelease.Decision.KeepSome -> stale.filterNot { it in decision.kept }
        }
        if (stale.size > release.size) AppLogger.i(TAG, "releaseStaleWork: ${stale.size - release.size} row(s) kept for queued or live work")

        // A stopped "transcribe again" (#72) gets its previous transcript back rather than losing it, and a row
        // the run has already put back (finished again by now) is never touched: the two cleanups race on Stop.
        release.forEach {
            if (!TranscribeAgainBackup.restore(context, dao, it) &&
                dao.findTranscript(it)?.state != TranscriptState.DONE
            ) dao.deleteFor(it)
        }
        return release.size
    }

}
