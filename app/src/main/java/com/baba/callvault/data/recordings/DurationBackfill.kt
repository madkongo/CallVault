/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.room.withTransaction
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.CallGuard
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.TimeUnit

/**
 * Reading a recording's length off its file, with a budget (G16 §3.3, #386, BabApps #446).
 *
 * A list pass reads at most [MAX_PROBES_PER_PASS] lengths and stops after [PROBE_BUDGET_MS] of probing; whatever is left is read by
 * [DurationBackfillWorker], in transactions of [BATCH_SIZE]. Each probe is a SAF descriptor open plus a MediaExtractor, so an unbounded
 * pass after a seed of thousands of rows held the whole list back.
 *
 * **One selection rule.** Both paths take the call-log length from [CallLogLength.forRow] (the carrier-only rule is THERE)
 * and decide a probe with [needsProbe] on it: no stored length, no call-log length, and a device copy (a Drive copy would be a network
 * read). The precedence is unchanged: the stored length first, then the call log's ([RecordingsRepository.preferredKnownSeconds]).
 */
internal object DurationBackfill {

    private const val TAG = "CV:DurationBackfill"

    const val MAX_PROBES_PER_PASS = 20
    const val PROBE_BUDGET_MS = 1500L
    const val BATCH_SIZE = 50
    const val FAILED_PROBE_RETRY_MIN = 30

    /** Files whose length could not be read, shared by the list pass and the backfill (in memory; a restart tries each once more). */
    val failedProbes = FailedProbeMarks(retryAfterMs = FAILED_PROBE_RETRY_MIN * 60_000L)

    /** Whether a recording needs its length read off the file. */
    fun needsProbe(stored: Long?, fromCallLog: Long?, hasLocalCopy: Boolean): Boolean =
        stored == null && fromCallLog == null && hasLocalCopy

    /** The rows that need a length ([needsProbe]); [callLogSeconds] is [CallLogLength.forRow] for the row (the one call-log rule). */
    fun rowsToFill(rows: List<RecordingEntry>, callLogSeconds: (RecordingEntry) -> Long?): List<RecordingEntry> {
        return rows.filter { needsProbe(it.durationSeconds, callLogSeconds(it), it.localUri != null) }
    }

    /** A list pass's budget: [MAX_PROBES_PER_PASS] probes or [PROBE_BUDGET_MS], whichever ends first, on [clock] (elapsed ms). */
    class Budget(private val clock: () -> Long) {
        private val startedAt = clock()
        private var probes = 0
        fun allows(): Boolean = probes < MAX_PROBES_PER_PASS && clock() - startedAt < PROBE_BUDGET_MS
        fun spend() { probes++ }
    }

    /**
     * Reads one length with [probe] (ms, <= 0 for unreadable) and remembers it; a failure is marked so the file is not opened again
     * until it changes or [FAILED_PROBE_RETRY_MIN] passes, with one always-on line per mark (the name through [CallEndLog.safeName]).
     * Returns the seconds, or null. [store] writes a length (the list pass writes each at once; the backfill collects a batch).
     */
    suspend fun probeOne(
        context: Context, name: String, uri: Uri, size: Long, modified: Long, nowMs: Long, probe: (Uri) -> Long,
        store: suspend (String, Long) -> Unit,
    ): Long? {
        val probedMs = probe(uri)
        val read = probedMs.takeIf { it > 0 }?.let { (it + 500) / 1000 }
        if (read != null) {
            failedProbes.clear(name)
            store(name, read)
        } else if (failedProbes.markFailed(name, size, modified, nowMs)) {
            val shownName = Arg.recording(name)
            CallEndLog.record(
                context,
                SafeLine.of(LibraryLines.DURATION_UNREADABLE, shownName, Arg.bytes(size), Arg.count(FAILED_PROBE_RETRY_MIN)),
            )
        }
        return read
    }

    enum class Outcome { DONE, CALL, STOPPED, UNKNOWN }

    /**
     * Reads the lengths of [rows] (already chosen by [rowsToFill]) in batches of [BATCH_SIZE], skipping files marked unreadable,
     * and hands each batch's results to [write] (one transaction). A call between batches ends the run ([Outcome.CALL], retried).
     */
    suspend fun fill(
        context: Context,
        rows: List<RecordingEntry>,
        probe: (Uri) -> Long,
        inCall: () -> Boolean,
        isStopped: () -> Boolean,
        nowMs: () -> Long,
        write: suspend (List<Pair<String, Long>>) -> Unit,
    ): Outcome {
        val todo = rows.filterNot {
            failedProbes.shouldSkip(it.displayName, it.localSizeBytes ?: 0L, it.lastModified, nowMs())
        }
        for ((i, batch) in todo.chunked(BATCH_SIZE).withIndex()) {
            if (i > 0 && inCall()) return Outcome.CALL
            if (isStopped()) return Outcome.STOPPED
            val results = ArrayList<Pair<String, Long>>(batch.size)
            for (row in batch) {
                val uri = row.localUri?.toUri() ?: continue
                probeOne(context, row.displayName, uri, row.localSizeBytes ?: 0L, row.lastModified, nowMs(), probe) { n, s -> results += n to s }
            }
            if (results.isNotEmpty()) write(results)
        }
        return Outcome.DONE
    }

    /** The backfill over the whole catalog: the rows [rowsToFill] picks, with the call log read once. */
    suspend fun run(context: Context, isStopped: () -> Boolean): Outcome {
        val db = RecordingDatabase.get(context)
        val rows = RecordingCatalog.allOrNull(context) ?: return Outcome.UNKNOWN
        val merged = com.baba.callvault.utils.runCatchingSuspend { db.mergePartDao().allMergedNames().toSet() }.getOrNull() ?: return Outcome.UNKNOWN
        val startedAt = rows.associate { it.displayName to RecordingsRepository.parseName(it.displayName).startedAtMillis }
        val callLog = CallLogLength.read(context, CallLogLength.startsToAsk(startedAt.toList()))
        val todo = rowsToFill(rows) { row -> CallLogLength.forRow(row.displayName, startedAt[row.displayName], callLog, merged) }
        if (todo.isEmpty()) return Outcome.DONE
        val outcome = fill(
            context, todo,
            probe = { uri -> (RecordingsRepository.durationProbe ?: AudioDecoder::durationMs)(context, uri) },
            inCall = { CallGuard.shouldSkip(context, SafeLine.of(CallLines.GUARD_TRIGGER_DURATION_BACKFILL)) },
            isStopped = isStopped,
            nowMs = { android.os.SystemClock.elapsedRealtime() },
            write = { batch -> db.withTransaction { batch.forEach { (n, s) -> db.recordingDao().setDuration(n, s) } } },
        )
        val template = when (outcome) {
            Outcome.DONE -> LibraryLines.DURATION_BACKFILL_DONE
            Outcome.CALL -> LibraryLines.DURATION_BACKFILL_CALL
            Outcome.STOPPED -> LibraryLines.DURATION_BACKFILL_STOPPED
            Outcome.UNKNOWN -> LibraryLines.DURATION_BACKFILL_UNKNOWN
        }
        CallEndLog.record(context, SafeLine.of(template, Arg.count(todo.size)))
        return outcome
    }

}

/** Reads the lengths a list pass left over (G16 §3.3), as unique work (KEEP). A call between batches retries it (linear 15 min). */
class DurationBackfillWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = when (DurationBackfill.run(applicationContext) { isStopped }) {
        DurationBackfill.Outcome.CALL, DurationBackfill.Outcome.STOPPED -> Result.retry()
        DurationBackfill.Outcome.DONE, DurationBackfill.Outcome.UNKNOWN -> Result.success()
    }

    companion object {
        private const val TAG = "CV:DurationBackfill"
        const val WORK_NAME = "cv_duration_backfill"

        fun enqueue(context: Context) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<DurationBackfillWorker>()
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 15L, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
            }.onFailure { AppLogger.w(TAG, "Could not queue the duration backfill: ${it.javaClass.simpleName}") }
        }
    }
}
