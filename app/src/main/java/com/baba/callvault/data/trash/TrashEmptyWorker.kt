/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashFileLines
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * PART A owns this file. The timed empty (unique periodic, KEEP; F19), its daily retry of UNKNOWN entries (F8), and the drain at
 * app start. Held by the distribution freeze (FrozenConsumer.TRASH_EMPTY, F16): the freeze is read inside each step, right before
 * an act. One run: the drain (half-done steps first), then the due entries, then the low-space check (F13). Never on the call path:
 * it is WorkManager work, and the low-space empty runs only here.
 *
 * A failing step does not stop the next one; any failure asks WorkManager for a retry with its backoff (never an immediate re-run).
 */
class TrashEmptyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val trash = trashFor(applicationContext)
        val steps: List<suspend () -> Unit> = listOf(
            { trash.drain() },
            { trash.emptyExpired(System.currentTimeMillis()) },
            { trash.freeSpaceForRecording(0L) },
        )
        var failed = false
        for (step in steps) {
            try {
                step()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                TrashLog(applicationContext).line(SafeLine.of(TrashFileLines.WORKER_FAILED, Arg.cls(e)))
            }
        }
        return if (failed) Result.retry() else Result.success()
    }

    companion object {
        const val WORK_NAME = "cv_trash_empty"
        const val ONCE_NAME = "cv_trash_empty_now"

        /** Once a day: the timed empty, and the retry of an entry Drive could not answer for (F8). */
        private const val PERIOD_HOURS = 24L

        /** A seam for the tests; production always uses [RecordingTrash.get]. */
        internal var trashFor: (Context) -> RecordingTrash = { RecordingTrash.get(it) }

        /** Unique periodic work, ExistingPeriodicWorkPolicy.KEEP. Called from CallVaultApplication (part A's edit there). */
        fun schedule(context: Context) {
            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<TrashEmptyWorker>(PERIOD_HOURS, TimeUnit.HOURS).build(),
                )
            }.onFailure { TrashLog(context).line(SafeLine.of(TrashFileLines.SCHEDULE_FAILED, Arg.cls(it))) }
        }

        /** One run now (app start, after a trash that moved a phone copy). KEEP: one already queued or running is enough. */
        fun runOnce(context: Context) {
            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(ONCE_NAME, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<TrashEmptyWorker>().build())
            }.onFailure { TrashLog(context).line(SafeLine.of(TrashFileLines.SCHEDULE_FAILED, Arg.cls(it))) }
        }
    }
}
