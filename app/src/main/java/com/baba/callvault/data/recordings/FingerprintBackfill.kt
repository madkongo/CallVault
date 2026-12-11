/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.TimeUnit

/**
 * Takes the [FileFingerprint] of device copies that have none (C100), so that a later rename can be recognised. Runs in
 * the background shortly after a recording is catalogued and before a rescan; a bounded number per run, the rest next time.
 * A file that cannot be read keeps no fingerprint and is logged.
 */
object FingerprintBackfill {

    private const val TAG = "CV:Fingerprint"
    const val WORK_NAME = "cv_fingerprint_backfill"
    private const val PER_RUN = 100
    private const val BUDGET_MS = 8L * 60 * 1000
    const val CONTINUATION_SUFFIX = "_cont"

    fun schedule(context: Context, delayMinutes: Long = 1L) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<FingerprintBackfillWorker>()
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }.onFailure { AppLogger.w(TAG, "Could not queue the fingerprint backfill: ${it.message}") }
    }

    /** Fingerprints up to [limit] device copies that have none; returns how many were taken. */
    data class Progress(val taken: Int, val attempted: Int)

    /** Rows whose file could not be read in this process: not tried again until it restarts, so the rest get their turn. */
    private val unreadable = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    internal fun forgetUnreadableForTest() = unreadable.clear()

    /** One batch: what it took, how many it tried, and whether rows with no fingerprint are still waiting. */
    internal data class Batch(val taken: Int, val attempted: Int, val moreWaiting: Boolean)

    /**
     * One batch, then asks for another run when rows are still waiting. The worker uses [runBatches] instead, which
     * carries on inside ONE run: a follow-up queued from inside the running work under the same unique name was dropped
     * (KEEP), so the backfill stopped at 100 rows for ever (N2-063, BabApps #431).
     */
    suspend fun run(context: Context, limit: Int = PER_RUN): Progress {
        val batch = batch(context, limit)
        // A run that stopped at its cap leaves rows behind: ask for another instead of waiting for the next recording.
        if (batch.moreWaiting) schedule(context)
        return Progress(batch.taken, batch.attempted)
    }

    /** Batches of [batchSize] until none are waiting or [budgetMs] has passed; a follow-up carries on from there. */
    suspend fun runBatches(
        context: Context,
        batchSize: Int = PER_RUN,
        budgetMs: Long = BUDGET_MS,
        now: () -> Long = System::currentTimeMillis,
    ): Progress {
        val started = now()
        var taken = 0
        var attempted = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = batch(context, batchSize)
            taken += batch.taken
            attempted += batch.attempted
            if (!batch.moreWaiting || batch.attempted == 0) break
            if (now() - started >= budgetMs) {
                scheduleContinuation(context)
                break
            }
        }
        return Progress(taken, attempted)
    }

    /** A second unique name, so it is queued even while this run is the work with [WORK_NAME]. */
    private fun scheduleContinuation(context: Context) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<FingerprintBackfillWorker>().setInitialDelay(1L, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME + CONTINUATION_SUFFIX, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }.onFailure { AppLogger.w(TAG, "Could not queue the fingerprint backfill's follow-up: ${it.message}") }
    }

    private suspend fun batch(context: Context, limit: Int): Batch {
        val dao = RecordingDatabase.get(context).recordingDao()
        var taken = 0
        var failed = 0
        var moreWaiting = false
        for (row in dao.getAll()) {
            val uriText = row.localUri ?: continue
            if (row.fingerprint != null || uriText in unreadable) continue
            // Rows that could not be read count too: otherwise a front of unreadable rows is retried at full cost forever.
            if (taken + failed >= limit) { moreWaiting = true; break }
            val uri = uriText.toUri()
            val size = row.localSizeBytes?.takeIf { it > 0L } ?: continue
            val modified = runCatching { DocumentFile.fromSingleUri(context, uri)?.lastModified() }.getOrNull()?.takeIf { it > 0L }
            val print = modified?.let { FileFingerprint.of(context, uri, size, it) }
            if (print == null) { unreadable += uriText; failed++; continue }
            dao.setFingerprint(row.displayName, uriText, print.encode())
            taken++
        }
        if (taken > 0 || failed > 0) {
            val line = SafeLine.of(LibraryLines.FINGERPRINT_RESULT, Arg.count(taken), Arg.count(failed))
            AppLogger.i(TAG, line.render())
            // Unreadable ones are an unknown that decides whether a later rename can be recognised: always-on.
            if (failed > 0) com.baba.callvault.system.storage.DriveCopyJournal.record(context, SafeLine.of(LibraryLines.FINGERPRINT_PREFIXED, Arg.line(line)))
        }
        return Batch(taken, taken + failed, moreWaiting)
    }
}

class FingerprintBackfillWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        FingerprintBackfill.runBatches(applicationContext)
        return Result.success()
    }
}
