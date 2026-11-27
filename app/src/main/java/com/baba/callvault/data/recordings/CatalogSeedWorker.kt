/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.userdata.UserDataReconciler
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.CallGuard
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.TimeUnit

/**
 * What a seed walks into the catalog: [rows] from the folder parts that could be read, and [unknownParts] (`device`, `drive`) for the
 * ones that could not. An unknown part is never "empty": the seed stays STARTED and tries again (§3.3).
 */
data class SeedPlan(val rows: List<RecordingEntry>, val unknownParts: List<String>)

/**
 * Seeds the catalog from the folders as unique work `cv_catalog_seed` (KEEP), off Home's list path (G16 §3.3, #386, H3, BabApps #446).
 * Linear 15 min retries while a folder part cannot be read (the Drive part also needs a validated network), at most [MAX_TRIES] runs
 * (15/30/45/60 min); then the run ends with the state still STARTED and the next list load enqueues it again (L4).
 */
class CatalogSeedWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val run = CatalogSeedRun(ctx, plan = { planOverride?.invoke(ctx) ?: RecordingsRepository.seedPlan(ctx) }, isStopped = { isStopped })
        return when (run.run(runAttemptCount)) {
            CatalogSeedRun.Outcome.DONE, CatalogSeedRun.Outcome.GAVE_UP, CatalogSeedRun.Outcome.UNKNOWN -> Result.success()
            CatalogSeedRun.Outcome.RETRY, CatalogSeedRun.Outcome.CALL, CatalogSeedRun.Outcome.STOPPED -> Result.retry()
        }
    }

    companion object {
        private const val TAG = "CV:CatalogSeed"
        const val WORK_NAME = "cv_catalog_seed"

        /** Runs per seed episode before it waits for the next list load (L4). */
        const val MAX_TRIES = 5
        const val RETRY_MINUTES = 15L

        /** Tests only: the folder walk. Null (the real walk) in the app. */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var planOverride: (suspend (Context) -> SeedPlan)? = null

        fun enqueue(context: Context) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<CatalogSeedWorker>()
                    .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_MINUTES, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
            }.onFailure { AppLogger.w(TAG, "Could not queue the catalog seed: ${it.javaClass.simpleName}") }
        }
    }
}

/**
 * One seed run: inserts the plan's rows with insert-ignore in batches of [BATCH], adopts each batch's user data (G01's reconcile:
 * stars, tags and merge manifests from the sidecars), and checks for a call between batches (a call → retry, L4). DONE is written only
 * when every folder part was read; otherwise the state stays STARTED and the rows of the parts that were read are kept.
 */
internal class CatalogSeedRun(
    private val context: Context,
    private val plan: suspend () -> SeedPlan,
    private val inCall: () -> Boolean = { CallGuard.shouldSkip(context, "catalog seed") },
    private val isStopped: () -> Boolean = { false },
    /** The user-data adoption per batch; null is the real [UserDataReconciler.reconcile]. */
    private val reconcile: (suspend (List<String>) -> Unit)? = null,
) {
    enum class Outcome { DONE, RETRY, GAVE_UP, CALL, STOPPED, UNKNOWN }

    suspend fun run(attempt: Int): Outcome {
        val db = RecordingDatabase.get(context)
        val p = try {
            plan()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val errorClass = e.javaClass.simpleName // the class only, never the message
            UsbDebuggingEvents.record(context, "catalog: seed could not walk the folders ($errorClass); state stays STARTED")
            return retryOrGiveUp(attempt, listOf("walk"))
        }
        var inserted = 0
        for ((i, batch) in p.rows.chunked(BATCH).withIndex()) {
            if (i > 0 && inCall()) {
                UsbDebuggingEvents.record(context, "catalog: seed paused for a call after $i batch(es); state stays STARTED, retried")
                return Outcome.CALL
            }
            if (isStopped()) return Outcome.STOPPED
            inserted += RecordingCatalog.seedBatch(context, batch, reconcile)
        }
        if (p.unknownParts.isNotEmpty()) return retryOrGiveUp(attempt, p.unknownParts, inserted)
        CatalogSeed.write(db, CatalogSeed.State.DONE)
        UsbDebuggingEvents.record(context, "catalog: seed done rows=${p.rows.size} inserted=$inserted")
        return Outcome.DONE
    }

    private fun retryOrGiveUp(attempt: Int, parts: List<String>, inserted: Int = 0): Outcome {
        val last = attempt + 1 >= CatalogSeedWorker.MAX_TRIES
        UsbDebuggingEvents.record(
            context,
            "catalog: seed part unknown (${parts.joinToString(",")}) inserted=$inserted; state stays STARTED; " +
                if (last) "try ${attempt + 1} of ${CatalogSeedWorker.MAX_TRIES} was the last, the next list load starts it again"
                else "try ${attempt + 2} of ${CatalogSeedWorker.MAX_TRIES} in about ${CatalogSeedWorker.RETRY_MINUTES * (attempt + 1)} min",
        )
        return if (last) Outcome.GAVE_UP else Outcome.RETRY
    }

    companion object {
        const val BATCH = 200
    }
}
