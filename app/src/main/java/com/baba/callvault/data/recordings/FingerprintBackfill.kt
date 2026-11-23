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

    suspend fun run(context: Context, limit: Int = PER_RUN): Progress {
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
            val line = "Fingerprinted $taken recording(s); $failed could not be read"
            AppLogger.i(TAG, line)
            // Unreadable ones are an unknown that decides whether a later rename can be recognised: always-on.
            if (failed > 0) com.baba.callvault.system.storage.DriveCopyJournal.record(context, "fingerprint: $line")
        }
        // A run that stopped at its cap leaves rows behind: ask for another instead of waiting for the next recording.
        if (moreWaiting) schedule(context)
        return Progress(taken, taken + failed)
    }
}

class FingerprintBackfillWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        FingerprintBackfill.run(applicationContext)
        return Result.success()
    }
}
