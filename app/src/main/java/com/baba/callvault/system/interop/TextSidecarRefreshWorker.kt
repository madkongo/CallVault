/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.FolderOverlap
import com.baba.callvault.utils.runCatchingSuspend
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/**
 * Brings the `.md` beside each recording whose text was deleted, and its Drive copy, in line with Room (G11-A2 §2.3, N2-108,
 * R2-M4, H3). It takes NO names from its input: it reads `sidecar_dirty`, which the delete wrote in its own transaction.
 *
 * Per run: one listing of the recording folder and one of the Drive folder (when Drive is in use), then
 * [TranscriptSidecar.applyFor] per marked name against those listings.
 *
 * | `applyFor` | the mark |
 * |---|---|
 * | WROTE (the design's WROTE and REWROTE), CLEARED, SKIPPED_BY_SETTING (the design's NOTHING: no file holds text) | cleared, only if no delete marked it again during the run (compare and set) |
 * | FAILED_KEPT, STOOD_DOWN (not decided) | kept, `attempts + 1`, `retry()` |
 * | a listing failed | every mark kept, `retry()` (a failed listing is never "no file") |
 *
 * Checklist Q35: offline is not a failure (a CONNECTED constraint when Drive is in use); real failures back off exponentially
 * (WorkManager caps it near 5 h) with no attempt cap and no per-boot stop; the app start queues it again while marks remain;
 * a stand-down never counts as done.
 */
object TextSidecarRefresh {

    const val WORK_NAME = "cv_text_sidecar_refresh"

    /** A mark older than this shows the Transcripts page's notice. */
    val NOTICE_AFTER_MS: Long = TimeUnit.MINUTES.toMillis(10)

    private const val TICK_MS = 60_000L

    /** One run's outcome: marks still held after it, and how many names failed or stood down in it. */
    data class Pass(val pending: Int, val failed: Int)

    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    /** The last (pending, failed) pair logged: a line only when it changes (logs by decision key, checklist 12). */
    @Volatile private var lastLogged: Pass? = null

    /** Queues the worker. [policy] APPEND_OR_REPLACE after a delete, KEEP at app start. No input: it reads the table. */
    fun enqueue(context: Context, policy: ExistingWorkPolicy) {
        val prefs = AppPreferences(context)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (driveFolder(prefs) != null) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_NAME, policy,
            OneTimeWorkRequestBuilder<TextSidecarRefreshWorker>().setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build(),
        )
    }

    /** The Drive folder the sidecar's Drive side uses now, or null when Drive is not in use (TranscriptSidecar.applyDrive). */
    private fun driveFolder(prefs: AppPreferences): android.net.Uri? {
        val drive = prefs.getDriveFolderUri() ?: return null
        if (prefs.getStorageTarget() == StorageTarget.LOCAL) return null
        if (FolderOverlap.overlaps(prefs.getRecordingFolderUri(), drive)) return null
        return drive
    }

    /** One pass over the marks, on IO (folder listings are provider round trips). Never creates the database (L1). */
    suspend fun runOnce(context: Context): Pass = withContext(Dispatchers.IO) { pass(context) }

    private suspend fun pass(context: Context): Pass {
        if (!TranscriptDatabase.exists(context)) return Pass(0, 0)
        val dao = TranscriptDatabase.get(context).textDeleteDao()
        val marks = dao.allDirty()
        if (marks.isEmpty()) return logged(context, Pass(0, 0))
        val prefs = AppPreferences(context)
        val files = TranscriptSidecar.files
        // One listing per side per run (the design's cost), not one per recording.
        val local = prefs.getRecordingFolderUri()?.let { folder -> files.list(context, folder)?.let { TranscriptSidecar.FolderIndex(folder, it) } ?: return listingFailed(context, dao, marks, "device") }
        val drive = driveFolder(prefs)?.let { folder -> files.list(context, folder)?.let { TranscriptSidecar.FolderIndex(folder, it) } ?: return listingFailed(context, dao, marks, "drive") }
        val settingOn = prefs.isWriteTranscriptSidecarEnabled()
        var failed = 0
        for (mark in marks) {
            when (TranscriptSidecar.applyFor(context, mark.displayName, settingOn, index = local, driveIndex = drive)) {
                TranscriptSidecar.SidecarApply.WROTE,
                TranscriptSidecar.SidecarApply.CLEARED,
                TranscriptSidecar.SidecarApply.SKIPPED_BY_SETTING -> dao.clearDirtyIf(mark.displayName, mark.since) // 0 rows: marked again; kept
                TranscriptSidecar.SidecarApply.FAILED_KEPT,
                TranscriptSidecar.SidecarApply.STOOD_DOWN -> { failed++; dao.countFailedRun(mark.displayName, mark.since) }
            }
        }
        return logged(context, Pass(pending = dao.dirtyCount(), failed = failed))
    }

    private suspend fun listingFailed(
        context: Context, dao: com.baba.callvault.data.transcripts.db.TextDeleteDao,
        marks: List<com.baba.callvault.data.transcripts.db.SidecarDirtyEntry>, side: String,
    ): Pass {
        marks.forEach { dao.countFailedRun(it.displayName, it.since) }
        CallEndLog.record(context, "text sidecar refresh: $side folder unread; every file kept to retry")
        return logged(context, Pass(pending = marks.size, failed = marks.size))
    }

    private fun logged(context: Context, pass: Pass): Pass {
        if (lastLogged != pass) {
            lastLogged = pass
            CallEndLog.record(context, "text sidecar refresh: ${pass.pending} pending, ${pass.failed} failed")
        }
        return pass
    }

    /**
     * How many recordings' `.md` files have held deleted text for more than [NOTICE_AFTER_MS] (the Transcripts page's notice).
     * Re-counted when the marks change and once a minute. 0 without a database (never created to look).
     */
    fun staleCount(context: Context): Flow<Int> {
        if (!TranscriptDatabase.exists(context)) return flowOf(0)
        val ticks = flow { while (true) { emit(Unit); delay(TICK_MS) } }
        return TranscriptDatabase.get(context).textDeleteDao().observeDirtySince()
            .combine(ticks) { since, _ -> since.count { it < clock() - NOTICE_AFTER_MS } }
            .distinctUntilChanged()
            .catch {
                val failureClass = it.javaClass.simpleName
                CallEndLog.record(context, "text sidecar refresh: pending marks unread for the notice ($failureClass)")
                emit(0)
            }
    }

    @VisibleForTesting
    internal fun resetForTest() {
        lastLogged = null
        clock = System::currentTimeMillis
    }
}

/** The worker for [TextSidecarRefresh]. Its input is ignored on purpose: the marks are the to-do list. */
class TextSidecarRefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        repeat(MAX_PASSES) {
            val pass = runCatchingSuspend { TextSidecarRefresh.runOnce(applicationContext) }.getOrElse {
                val failureClass = it.javaClass.simpleName
                CallEndLog.record(applicationContext, "text sidecar refresh: marks unread ($failureClass); retried")
                return Result.retry()
            }
            if (pass.pending == 0) return Result.success()
            // A failure backs off; marks a delete added during this pass (nothing failed) are taken at once.
            if (pass.failed > 0) return Result.retry()
        }
        return Result.retry()
    }

    private companion object {
        const val MAX_PASSES = 3
    }
}
