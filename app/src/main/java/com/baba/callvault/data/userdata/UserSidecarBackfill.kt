/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.merge.HiddenMergeParts
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The first run of this version (BabApps #431, section 6): every star, tag and merge output that was marked before the user
 * block existed gets its block written beside the call, so the star survives a reinstall.
 *
 * The progress IS the ledger. One SQL statement gives every marked name a dirty ledger row (idempotent: a name that has
 * one keeps it); then the dirty rows are written, starred first, then tagged, then merge outputs, in batches of [BATCH],
 * for at most [BUDGET_MS] per run, with [ensureActive] between rows. A kill or a reboot loses nothing: the next run finds
 * the rows still dirty. A row that fails (Drive offline, file gone) records its error and the run moves on; it is tried
 * again by a later run, at most one every [RETRY_HOURS] hours. While this runs the database still has every star, so the
 * clean-up keeps them (rule (a)); a starred call renamed in that window is kept by the size of its parked record (rule (d)).
 */
object UserSidecarBackfill {

    private const val TAG = "CV:UserBackfill"
    const val WORK_NAME = "cv_user_sidecar_backfill"
    const val CONTINUATION_SUFFIX = "_cont"
    private const val NOW_SUFFIX = "_now"
    const val DISABLE_PROPERTY = "cv.noBackfillNow"
    const val BATCH = 50
    /** Most passes (a write batch or a queue drain) one run makes; a run that reaches it stops and waits for the next one. */
    const val MAX_PASSES = 100
    const val BUDGET_MS = 8L * 60 * 1000
    private const val RETRY_HOURS = 6L

    /** The pass cap for a run that starts with [dirtyAtStart] dirty rows: one write pass per batch is progress, not a stall. */
    internal fun passCap(dirtyAtStart: Int, batch: Int): Int = batch.coerceAtLeast(1).let { b -> MAX_PASSES + (dirtyAtStart + b - 1) / b }

    /** Never 0: a zero-delay continuation recurses inline under a synchronous executor and spins a run that made no progress. */
    const val MIN_CONTINUATION_MINUTES = 1L

    /** [moreWaiting]: the budget ran out with work left. [stalled]: passes kept making work without finishing any (a guard stopped the run). */
    data class Report(val written: Int, val failed: Int, val moreWaiting: Boolean, val stalled: Boolean = false)

    /** Queued on every app start: cheap when there is nothing to do. */
    fun schedule(context: Context) {
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<UserSidecarBackfillWorker>().setInitialDelay(1, TimeUnit.MINUTES).build(),
            )
        }.onFailure { AppLogger.w(TAG, "Could not queue the user-data backfill: ${it.javaClass.simpleName}") }
    }

    /**
     * Queued as soon as a pass left names unchecked (a reinstall with more sidecars than one pass reads): the rest is worked off in
     * this session, in batches, without waiting for the next process start (round 3, N2). Does nothing when one is already queued.
     */
    fun scheduleNow(context: Context) {
        // Unit tests share one JVM, one database and a static folder fake: a worker left running by one test would drain another's
        // queue. The test task sets this property; the one test about this scheduling clears it for its own duration.
        if (System.getProperty(DISABLE_PROPERTY) == "true") return
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME + NOW_SUFFIX, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<UserSidecarBackfillWorker>().build(),
            )
        }.onFailure { AppLogger.w(TAG, "Could not queue the rest of the user-data check: ${it.javaClass.simpleName}") }
    }

    /** Gives every marked name a dirty ledger row; returns how many rows are dirty now. Safe to repeat. */
    suspend fun seed(context: Context, now: Long = System.currentTimeMillis()): Int {
        if (!TranscriptDatabase.exists(context)) return 0
        val db = TranscriptDatabase.get(context)
        db.userSyncDao().seedFromMarked(now)
        RecordingDatabase.get(context).mergePartDao().allMergedNames().forEach { db.userSyncDao().ensureDirty(it, now) }
        // A parked call's data and a hidden merge part have no file to put a block beside: no ledger row for them (round 2, M2).
        val hidden = HiddenMergeParts.now(context)
        db.userSyncDao().all().filter { it.displayName.startsWith(UserDataStore.PARKED_PREFIX) || it.displayName in hidden }
            .filter { it.isDirty }.forEach { db.userSyncDao().deleteFor(it.displayName) }
        return db.userSyncDao().dirtyCount()
    }

    /** Writes dirty rows in batches until none are left or the budget is spent. */
    suspend fun runBatches(
        context: Context,
        writer: UserSidecar = UserSidecar(context),
        budgetMs: Long = BUDGET_MS,
        batch: Int = BATCH,
        now: () -> Long = System::currentTimeMillis,
        /** One pass over the reconcile queue; a seam so a test can inject one that keeps making work. */
        drainer: suspend (Context) -> Unit = { UserDataReconciler.drain(it) },
    ): Report {
        if (!TranscriptDatabase.exists(context)) return Report(0, 0, false)
        val tdb = TranscriptDatabase.get(context)
        val passCap = passCap(seed(context, now()), batch)
        val started = now()
        var written = 0
        var failed = 0
        val failedNames = HashSet<String>()
        // One listing per folder for the whole run, not one per call (round 2, M3).
        val session = UserSidecar.Session()
        var passes = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            // The budget is checked at the TOP of every pass, so no path can loop past it (round 4, M2).
            if (now() - started >= budgetMs) return Report(written, failed, true)
            // A run that keeps finding work without finishing any stops here and waits for the next one: no immediate continuation.
            if (++passes > passCap) {
                AppLogger.w(TAG, "The user-data run stopped after $passCap passes without finishing; the next run carries on")
                return Report(written, failed, moreWaiting = false, stalled = true)
            }
            val dirty = tdb.userSyncDao().dirtyNames().filterNot { it in failedNames }
            if (dirty.isEmpty()) {
                // The persisted reconcile queue: drained to the end, a pass of reads at a time (round 2, H1).
                while (UserDataReconciler.hasPending(context)) {
                    currentCoroutineContext().ensureActive()
                    if (now() - started >= budgetMs) return Report(written, failed, true)
                    if (++passes > passCap) return Report(written, failed, moreWaiting = false, stalled = true)
                    val before = UserDataReconciler.progressMark(context)
                    drainer(context)
                    if (UserDataReconciler.progressMark(context) == before) break // no progress: do not spin
                }
                // The drain can have dirtied rows (a star adopted, a block to rewrite): write those too.
                if (tdb.userSyncDao().dirtyNames().any { it !in failedNames }) continue
                return Report(written, failed, false) // anything still queued waits for the next run (see the worker)
            }
            val starred = tdb.favouriteDao().allFavourites().toSet()
            val tagged = runCatchingSuspend { tdb.tagDao().allTagged() }.getOrDefault(emptyList()).toSet()
            val ordered = dirty.sortedBy { if (it in starred) 0 else if (it in tagged) 1 else 2 }.take(batch)
            for (name in ordered) {
                currentCoroutineContext().ensureActive()
                if (now() - started >= budgetMs) return Report(written, failed, true)
                if (writer.writeFor(name, session = session) == UserSidecar.Outcome.FAILED) { failed++; failedNames += name } else written++
            }
        }
    }

    internal fun scheduleContinuation(context: Context, delayMinutes: Long) {
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME + CONTINUATION_SUFFIX, ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<UserSidecarBackfillWorker>().setInitialDelay(delayMinutes.coerceAtLeast(MIN_CONTINUATION_MINUTES), TimeUnit.MINUTES).build(),
            )
        }.onFailure { AppLogger.w(TAG, "Could not queue the backfill's follow-up: ${it.javaClass.simpleName}") }
    }

    internal fun retryDelayHours() = RETRY_HOURS
}

class UserSidecarBackfillWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val report = UserSidecarBackfill.runBatches(applicationContext)
        FolderHealth.refresh(applicationContext) // drops a removed folder's state and settles the "clean-up is paused" notice
        if (report.written > 0 || report.failed > 0) {
            // Counts only: no name, tag or number.
            DriveCopyJournal.record(applicationContext, SafeLine.of(LibraryLines.USERDATA_SIDECARS_WRITTEN, Arg.count(report.written), Arg.count(report.failed), Arg.flag(report.moreWaiting)))
        }
        when {
            report.moreWaiting -> UserSidecarBackfill.scheduleContinuation(applicationContext, UserSidecarBackfill.MIN_CONTINUATION_MINUTES) // out of time, and it progressed: carry on in a minute
            report.failed > 0 || report.stalled -> UserSidecarBackfill.scheduleContinuation(applicationContext, UserSidecarBackfill.retryDelayHours() * 60)
            UserDataReconciler.hasPending(applicationContext) -> UserSidecarBackfill.scheduleContinuation(applicationContext, UserSidecarBackfill.retryDelayHours() * 60)
        }
        return Result.success()
    }
}
