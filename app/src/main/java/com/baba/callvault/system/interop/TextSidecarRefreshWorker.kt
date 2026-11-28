/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.interop

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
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
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOn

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
 * Two works (review r1 MED): the DEVICE pass ([TextSidecarRefreshWorker], no network constraint) runs at once, offline included.
 * With Drive in use it brings only the device `.md` in line and never clears a mark; the DRIVE pass
 * ([TextSidecarDriveRefreshWorker], CONNECTED) does both sides and clears. With no Drive in use the device pass is the whole
 * pass and clears.
 *
 * Checklist Q35: offline is not a failure (only the Drive pass waits for a network); real failures back off exponentially
 * (WorkManager caps it near 5 h) with no attempt cap and no per-boot stop; the app start queues it again while marks remain;
 * a stand-down never counts as done.
 */
object TextSidecarRefresh {

    const val WORK_NAME = "cv_text_sidecar_refresh"
    const val DRIVE_WORK_NAME = "cv_text_sidecar_refresh_drive"

    /** Which pass: [DEVICE] runs with no network; [DRIVE] is the full pass, queued only while Drive is in use. */
    enum class Side { DEVICE, DRIVE }

    private const val WORK_QUERY_SECONDS = 5L

    /** A mark older than this shows the Transcripts page's notice. */
    val NOTICE_AFTER_MS: Long = TimeUnit.MINUTES.toMillis(10)

    private const val TICK_MS = 60_000L

    /** The notice's re-count period. A seam for tests. */
    @VisibleForTesting
    internal var tickMs: Long = TICK_MS

    /** One run's outcome: marks still held after it, and how many names failed or stood down in it. */
    data class Pass(val pending: Int, val failed: Int)

    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    /** The last (pending, failed) pair logged: a line only when it changes (logs by decision key, checklist 12). */
    @Volatile private var lastLogged: Pass? = null

    /**
     * Queues the device pass and, while Drive is in use, the Drive pass. [policy] APPEND_OR_REPLACE after a delete, KEEP at app
     * start. After a delete, a pass that is only WAITING to retry (backing off) is replaced instead, so a fresh delete never waits
     * hours behind it (review r1 LOW); the compare-and-set clear makes a restarted pass safe. No input: they read the table.
     * Blocking (one bounded WorkManager query per work): callers are off main (the FIFO consumer, app start on IO).
     */
    fun enqueue(context: Context, policy: ExistingWorkPolicy) {
        val wm = WorkManager.getInstance(context)
        enqueueOne(wm, WORK_NAME, policy, OneTimeWorkRequestBuilder<TextSidecarRefreshWorker>(), NetworkType.NOT_REQUIRED)
        if (driveFolder(AppPreferences(context)) != null) {
            enqueueOne(wm, DRIVE_WORK_NAME, policy, OneTimeWorkRequestBuilder<TextSidecarDriveRefreshWorker>(), NetworkType.CONNECTED)
        }
    }

    private fun enqueueOne(
        wm: WorkManager, name: String, requested: ExistingWorkPolicy,
        builder: androidx.work.OneTimeWorkRequest.Builder, network: NetworkType,
    ) {
        val request = builder.setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build()
        wm.enqueueUniqueWork(name, policyFor(wm, name, requested), request)
    }

    /** REPLACE when the existing work is enqueued only to retry; an unread answer keeps [requested] (never a guess). */
    private fun policyFor(wm: WorkManager, name: String, requested: ExistingWorkPolicy): ExistingWorkPolicy {
        if (requested != ExistingWorkPolicy.APPEND_OR_REPLACE) return requested
        return policyFor(runCatching { wm.getWorkInfosForUniqueWork(name).get(WORK_QUERY_SECONDS, TimeUnit.SECONDS) }.getOrNull(), requested)
    }

    /** The rule alone: [infos] null (unread, timed out) keeps [requested]. */
    internal fun policyFor(infos: List<androidx.work.WorkInfo>?, requested: ExistingWorkPolicy): ExistingWorkPolicy {
        if (requested != ExistingWorkPolicy.APPEND_OR_REPLACE || infos == null) return requested
        val waitingToRetry = infos.any { it.state == androidx.work.WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 }
        return if (waitingToRetry) ExistingWorkPolicy.REPLACE else requested
    }

    /** Whether the sidecar's Drive side is in use now. */
    fun driveInUse(context: Context): Boolean = driveFolder(AppPreferences(context)) != null

    /** The Drive folder the sidecar's Drive side uses now, or null when Drive is not in use (TranscriptSidecar.applyDrive). */
    private fun driveFolder(prefs: AppPreferences): android.net.Uri? {
        val drive = prefs.getDriveFolderUri() ?: return null
        if (prefs.getStorageTarget() == StorageTarget.LOCAL) return null
        if (FolderOverlap.overlaps(prefs.getRecordingFolderUri(), drive)) return null
        return drive
    }

    /** One pass over the marks, on IO (folder listings are provider round trips). Never creates the database (L1). */
    suspend fun runOnce(context: Context, side: Side = Side.DRIVE): Pass = withContext(Dispatchers.IO) {
        if (side == Side.DEVICE && driveFolder(AppPreferences(context)) != null) devicePass(context) else pass(context)
    }

    /**
     * The device `.md` only, while Drive is in use: never clears a mark (the Drive pass owns it). [Pass.pending] is the marks held,
     * [Pass.failed] the device failures (a failed listing fails them all).
     */
    private suspend fun devicePass(context: Context): Pass {
        if (!TranscriptDatabase.exists(context)) return Pass(0, 0)
        val marks = TranscriptDatabase.get(context).textDeleteDao().allDirty()
        if (marks.isEmpty()) return Pass(0, 0)
        val prefs = AppPreferences(context)
        val folder = prefs.getRecordingFolderUri() ?: return Pass(marks.size, 0)
        val listing = TranscriptSidecar.files.list(context, folder) ?: run {
            CallEndLog.record(context, "text sidecar refresh: device folder unread; the device pass retries")
            return Pass(marks.size, marks.size)
        }
        val local = TranscriptSidecar.FolderIndex(folder, listing)
        val settingOn = prefs.isWriteTranscriptSidecarEnabled()
        val failed = marks.count { mark ->
            val r = TranscriptSidecar.applyFor(context, mark.displayName, settingOn, index = local, drive = false)
            r == TranscriptSidecar.SidecarApply.FAILED_KEPT || r == TranscriptSidecar.SidecarApply.STOOD_DOWN
        }
        if (failed > 0) CallEndLog.record(context, "text sidecar refresh: device pass, $failed file(s) not brought in line; retried")
        return Pass(marks.size, failed)
    }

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

    @LegacyAlwaysOnLine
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
     * Re-counted when the marks change and once a minute. While there is no database it answers 0 and looks again every tick
     * (review r1 L5: a database created after the page opened is picked up), never creating one; all on IO.
     */
    fun staleCount(context: Context): Flow<Int> = flow {
        while (!TranscriptDatabase.exists(context)) {
            emit(0)
            delay(tickMs)
        }
        val ticks = flow { while (true) { emit(Unit); delay(tickMs) } }
        emitAll(
            TranscriptDatabase.get(context).textDeleteDao().observeDirtySince()
                .combine(ticks) { since, _ -> since.count { it < clock() - NOTICE_AFTER_MS } },
        )
    }
        .distinctUntilChanged()
        .catch {
            val failureClass = it.javaClass.simpleName
            CallEndLog.record(context, "text sidecar refresh: pending marks unread for the notice ($failureClass)")
            emit(0)
        }
        .flowOn(Dispatchers.IO)

    @VisibleForTesting
    internal fun resetForTest() {
        lastLogged = null
        clock = System::currentTimeMillis
        tickMs = TICK_MS
    }
}

/**
 * The device pass of [TextSidecarRefresh] (no network constraint). Its input is ignored on purpose: the marks are the to-do list.
 * While Drive is in use it succeeds once the device files are in line (the Drive pass holds the marks); otherwise it is the full pass.
 */
class TextSidecarRefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = TextSidecarPasses.run(applicationContext, TextSidecarRefresh.Side.DEVICE)
}

/** The Drive pass of [TextSidecarRefresh] (CONNECTED): both sides, and it clears the marks. Its input is ignored. */
class TextSidecarDriveRefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = TextSidecarPasses.run(applicationContext, TextSidecarRefresh.Side.DRIVE)
}

internal object TextSidecarPasses {
    private const val MAX_PASSES = 3

    suspend fun run(context: Context, side: TextSidecarRefresh.Side): ListenableWorker.Result {
        val driveOwnsMarks = side == TextSidecarRefresh.Side.DEVICE && TextSidecarRefresh.driveInUse(context)
        repeat(MAX_PASSES) {
            val pass = runCatchingSuspend { TextSidecarRefresh.runOnce(context, side) }.getOrElse {
                val failureClass = it.javaClass.simpleName
                CallEndLog.record(context, "text sidecar refresh: marks unread ($failureClass); retried")
                return ListenableWorker.Result.retry()
            }
            if (pass.failed > 0) return ListenableWorker.Result.retry()
            // The device pass while Drive is in use: the device files are in line; the Drive pass clears the marks.
            if (driveOwnsMarks || pass.pending == 0) return ListenableWorker.Result.success()
            // Marks a delete added during this pass (nothing failed) are taken at once.
        }
        return ListenableWorker.Result.retry()
    }
}
