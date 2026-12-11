/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.Worker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.ConcurrentHashMap

/**
 * Which workers run while a database is newer than this build (G17-C, design W3-G17 §14.1, design review r2 M5-5). ONE list for
 * the whole app instead of a line in every worker: [NewerDataWorkerFactory] reads it, and DatabaseWorkersGuardTest fails on any
 * worker class in main that is on neither list (or on both).
 *
 * - [SKIP]: reads or writes a database. While the data is newer it is replaced by [SkippedForNewerDataWorker]: a success with
 *   `skipped=newer_data` (no retry, no back-off loop, nothing changed). Its periodic schedule stays, so it runs again in the
 *   newer build. Skipping a sweep (retention, sync) keeps every file: UNKNOWN keeps.
 * - [RUN]: publishes recordings into the folder (their catalog writes fail inside `runCatching` and are logged; the file is
 *   published), or never touches a database (updates, models, the battery and Wi-Fi helpers).
 *
 * A worker on neither list (a new class the guard test has not seen) is SKIPPED while the data is newer: doing nothing keeps data.
 */
object NewerDataSkips {
    val RUN: Set<String> = setOf(
        // Publishers: they put the call's file into the folder.
        "CutOffRescueWorker", "WaitingRecordingsWorker", "FolderWatchWorker", "CutOffRepairWorker",
        // No database at all.
        "UpdateCheckWorker", "UpdateInstallWorker", "UpdateReadyWorker", "ModelDownloadWorker", "ModelTransferWorker",
        "WifiJoinApprovalWorker", "KeepAliveRetryWorker", "PassWorker", "TransferSnapshotWorker",
    )

    val SKIP: Set<String> = setOf(
        "TranscriptionWorker", "TranscriptionKickWorker", "TranscriptionHeldCheckWorker", "SummaryWorker",
        "TranscriptSidecarBackfillWorker", "TextSidecarRefreshWorker", "TextSidecarDriveRefreshWorker", "SidecarMarkCheckWorker",
        "RetentionSweepWorker", "SyncSweepWorker", "RecordingCopyWorker", "DriveCatchUpWorker",
        "UnrepairedActionWorker", "OriginalActionWorker", "RepairScanWorker",
        "FingerprintBackfillWorker", "UserDeleteWorker", "OwnPublishDrainWorker", "DrivePresenceWorker", "DurationBackfillWorker",
        "CatalogSeedWorker", "WaveformDrawWorker", "AppCallJoinSuggestionWorker", "AppCallJoinWorker",
        "UserSidecarBackfillWorker", "UserSidecarWorker",
        "AfterCallDeleteWorker", "AfterCallKeepWorker", "AfterCallUnansweredWorker",
        // Empties the trash (deletes files, runs the cascade): never against data from a newer build.
        "TrashEmptyWorker",
    )

    const val OUTPUT_KEY = "skipped"
    const val OUTPUT_VALUE = "newer_data"

    /** [workerClassName] is WorkManager's `Class.getName()`: the simple name is after the last `.` and any `$`. */
    fun shouldSkip(workerClassName: String): Boolean =
        simpleName(workerClassName) !in RUN

    internal fun simpleName(workerClassName: String): String = workerClassName.substringAfterLast('.').substringAfterLast('$')
}

/**
 * The app's WorkManager factory (installed by CallVaultApplication's Configuration). While [SchemaGuard] refuses a database (NEWER or HELD),
 * a worker that is not on [NewerDataSkips.RUN] is replaced by [SkippedForNewerDataWorker]; otherwise it returns null, and
 * WorkManager builds the worker as it always has. Runs on WorkManager's own threads, never on the call path. One line per worker
 * class per process.
 */
object NewerDataWorkerFactory : WorkerFactory() {

    private val told = ConcurrentHashMap.newKeySet<String>()

    override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? {
        if (!NewerDataSkips.shouldSkip(workerClassName)) return null
        // r2 M3: a database the pre-read could not judge is opened for real first (once per process), so the decision is exact.
        val refused = runCatching { SchemaGuard.settle(appContext); SchemaGuard.refusedAny(appContext) }.getOrDefault(false)
        if (!refused) return null
        val name = NewerDataSkips.simpleName(workerClassName)
        if (told.add(name)) {
            val cls = runCatching { Arg.cls(Class.forName(workerClassName).kotlin) }.getOrElse { Arg.skeleton(name) }
            runCatching { CallEndLog.record(appContext, SafeLine.of(LibraryLines.WORKER_SKIPPED_NEWER, cls)) }
        }
        return SkippedForNewerDataWorker(appContext, workerParameters)
    }

    internal fun resetForTest() = told.clear()
}

/** What a skipped worker becomes: a success that says why, so an observer can tell a skip from real work. */
class SkippedForNewerDataWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = Result.success(workDataOf(NewerDataSkips.OUTPUT_KEY to NewerDataSkips.OUTPUT_VALUE))
}
