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
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.LibraryWords
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.userdata.SidecarFolderIo
import com.baba.callvault.data.userdata.UserDataReconciler
import com.baba.callvault.data.userdata.UserSidecar
import com.baba.callvault.data.userdata.UserSidecarBackfill
import com.baba.callvault.system.storage.CloudCopyPolicy
import com.baba.callvault.system.storage.DriveCopier
import com.baba.callvault.system.storage.DriveCopyClient
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.CallGuard
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first

/**
 * What a seed walks into the catalog: [rows] from the folder parts that could be read, and [unknownParts] (`device`, `drive`) for the
 * ones that could not. An unknown part is never "empty": the seed stays STARTED and tries again (§3.3).
 */
data class SeedPlan(val rows: List<RecordingEntry>, val unknownParts: List<String>) {
    companion object {
        /** The Drive part was not tried: no validated network. Not a failure of the folder, so not a counted try (round 3, R2-M1). */
        const val DRIVE_OFFLINE = "drive-offline"
        /** #539: the trash could not be read (logged always-on where it was read). Nothing seeds, and it is not a counted try (review M9). */
        const val TRASH_UNREADABLE = "trash-unreadable"
    }
}

/**
 * Seeds the catalog from the folders as unique work `cv_catalog_seed`, off Home's list path (G16 §3.3, #386, H3, BabApps #446).
 * Linear 15 min retries while a folder part cannot be read (the Drive part also needs a validated network), at most [MAX_TRIES] runs
 * (15/30/45/60 min). Then the run ends with the state still STARTED and the give-up recorded: nothing restarts it until the folder
 * setting changes or the user pulls to refresh (round 2, M1). A list load restarts a STARTED seed at most once an hour.
 */
class CatalogSeedWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val run = CatalogSeedRun(
            ctx,
            plan = { planOverride?.invoke(ctx) ?: RecordingsRepository.seedPlan(ctx) },
            isStopped = { isStopped },
            openCopier = { copierFactory?.invoke(ctx) ?: DriveCopyClient(ctx, honorStop = false) },
        )
        return when (run.run(runAttemptCount)) {
            CatalogSeedRun.Outcome.DONE, CatalogSeedRun.Outcome.GAVE_UP, CatalogSeedRun.Outcome.UNKNOWN -> Result.success()
            CatalogSeedRun.Outcome.RETRY, CatalogSeedRun.Outcome.CALL, CatalogSeedRun.Outcome.STOPPED -> Result.retry()
        }
    }

    companion object {
        private const val TAG = "CV:CatalogSeed"
        const val WORK_NAME = "cv_catalog_seed"

        /** Runs per seed episode before it waits for a folder change or a pull (L4, round 2 M1). */
        const val MAX_TRIES = 5
        const val RETRY_MINUTES = 15L

        /** How long [releaseNetworkWaitIfNone] waits for WorkManager's queue; on a timeout the seed is simply left as it is (logged). */
        private const val WORK_QUERY_TIMEOUT_MS = 10_000L

        /** Tests only: the folder walk. Null (the real walk) in the app. */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var planOverride: (suspend (Context) -> SeedPlan)? = null

        /** Tests only: stands in for the `:drive` copier. Null (the real [DriveCopyClient]) in the app. */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var copierFactory: ((Context) -> DriveCopier)? = null

        /**
         * The seed's constraints: a connection whenever the setting has a Drive folder (Both or Drive-only), so WorkManager waits for
         * the network instead of running a seed that cannot read its Drive part (round 3, R2-M1). Connected is not validated: a run on
         * a network that is not validated waits again without a counted try ([SeedPlan.DRIVE_OFFLINE]).
         */
        fun constraintsFor(context: Context): Constraints {
            val prefs = AppPreferences(context)
            val needsDrive = prefs.getStorageTarget() != StorageTarget.LOCAL && prefs.getDriveFolderUri() != null
            return if (needsDrive) Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build() else Constraints.NONE
        }

        /** KEEP for a list load; [replace] (REPLACE) for the user's own pull-to-refresh. */
        fun enqueue(context: Context, replace: Boolean = false) {
            tryEnqueue(context, replace)?.let { AppLogger.w(TAG, "Could not queue the catalog seed: ${it.javaClass.simpleName}") }
        }

        /** Queues the seed; the failure, or null when it was queued. */
        private fun tryEnqueue(context: Context, replace: Boolean): Throwable? = runCatching {
            val request = OneTimeWorkRequestBuilder<CatalogSeedWorker>()
                .setConstraints(constraintsFor(context))
                .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_MINUTES, TimeUnit.MINUTES)
                .build()
            val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, policy, request)
        }.exceptionOrNull()

        /**
         * Row 93 (BabApps #528, R3-L1): when the seed's constraints are now NONE (device-only, or the Drive folder removed while the
         * target stayed Both/Drive), a seed still QUEUED under a network constraint (the old setting's) is replaced by one with no
         * constraint, so it does not wait for a network it no longer needs. A running seed is left alone. The queue is read with a
         * suspending flow bounded by [WORK_QUERY_TIMEOUT_MS], so no thread is blocked, and the call survives its caller's scope ending.
         * The check and the REPLACE are not one step: a seed that starts in between is cancelled and started again. That is safe: the
         * seed only inserts what is missing (insert-ignore) and its try count lives in the catalog meta table, not in WorkManager.
         * A failure is logged always-on; the queued seed then simply runs when the network is back.
         */
        suspend fun releaseNetworkWaitIfNone(context: Context) {
            if (constraintsFor(context) != Constraints.NONE) return
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                var released = false
                val failure = com.baba.callvault.utils.runCatchingSuspend {
                    val infos = kotlinx.coroutines.withTimeoutOrNull(WORK_QUERY_TIMEOUT_MS) {
                        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WORK_NAME).first()
                    } ?: throw java.util.concurrent.TimeoutException("work queue not answered")
                    if (infos.any { it.state == androidx.work.WorkInfo.State.ENQUEUED && it.constraints.requiredNetworkType != NetworkType.NOT_REQUIRED }) tryEnqueue(context, replace = true).also { released = it == null } else null
                }.let { it.exceptionOrNull() ?: it.getOrNull() }
                if (failure != null) {
                    AppLogger.w(TAG, "Could not release the queued catalog seed: ${failure.javaClass.simpleName}")
                    UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_SEED_NETWORK_RELEASE_FAILED, Arg.cls(failure)))
                } else if (released) {
                    UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_SEED_NETWORK_RELEASED))
                }
            }
        }
    }
}

/**
 * One seed run (round 2, M1):
 * 1. the run's start is stamped (`seed_attempted_at`, the 1 h restart floor);
 * 2. the plan's rows go in with insert-ignore in batches of [BATCH], with a call check between batches (a call → retry, L4); only the
 *    names a batch newly inserts are put on G01's sidecar queue ([RecordingCatalog.seedBatch]);
 * 3. when this run inserted anything, the sidecars are checked ONCE, on folder listings made in the `:drive` copier, never in the app
 *    process; with nothing inserted nothing is listed (a queue left by an earlier, killed run goes to G01's own backfill worker);
 * 4. DONE only when every folder part was read; otherwise STARTED stays, the read parts' rows are kept, and the fifth try records a
 *    give-up for this folder setting.
 */
internal class CatalogSeedRun(
    private val context: Context,
    private val plan: suspend () -> SeedPlan,
    private val inCall: () -> Boolean = { CallGuard.shouldSkip(context, SafeLine.of(CallLines.GUARD_TRIGGER_CATALOG_SEED)) },
    private val isStopped: () -> Boolean = { false },
    private val openCopier: () -> DriveCopier = { DriveCopyClient(context, honorStop = false) },
    /** Tests only: the sidecar check for the newly inserted names; null is the real one (copier listings + G01's reconcile). */
    private val check: (suspend (List<String>) -> Unit)? = null,
) {
    enum class Outcome { DONE, RETRY, GAVE_UP, CALL, STOPPED, UNKNOWN }

    suspend fun run(attempt: Int): Outcome {
        val db = RecordingDatabase.get(context)
        val folderKey = CatalogSeed.folderKey(context)
        CatalogSeed.markAttempt(db)
        CatalogSeed.restore(db, folderKey)
        val p = try {
            plan()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_SEED_WALK_FAILED, Arg.cls(e)))
            return retryOrGiveUp(db, folderKey, attempt, listOf("walk"))
        }
        val inserted = ArrayList<String>()
        for ((i, batch) in p.rows.chunked(BATCH).withIndex()) {
            if (i > 0 && inCall()) {
                UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_SEED_PAUSED_FOR_CALL, Arg.count(i)))
                return Outcome.CALL
            }
            if (isStopped()) return Outcome.STOPPED
            // #539: the trash is re-read right before each write; unreadable writes nothing and the seed tries again.
            inserted += RecordingsRepository.seedBatchUnlessTrashed(context, batch) ?: return Outcome.RETRY
        }
        if (inserted.isNotEmpty()) {
            // The queue is on disk, so a call or a kill here loses nothing: the names wait for the next run or G01's backfill.
            if (inCall()) return Outcome.CALL
            val c = check
            if (c != null) c(inserted) else checkSidecars()
        } else if (UserDataReconciler.hasPending(context)) {
            UserSidecarBackfill.scheduleNow(context)
        }
        if (p.unknownParts.isNotEmpty()) return retryOrGiveUp(db, folderKey, attempt, p.unknownParts, inserted.size)
        CatalogSeed.markDone(db)
        UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_SEED_DONE, Arg.count(p.rows.size), Arg.count(inserted.size)))
        return Outcome.DONE
    }

    /** G01's reconcile over the queued names, once, with each configured folder listed once in the copier. */
    private suspend fun checkSidecars() {
        val prefs = AppPreferences(context)
        val folders = listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri())
        val listings = HashMap<String, DriveCopyProtocol.Listing?>()
        val copier = openCopier()
        try {
            for (f in folders) {
                val outcome = copier.call(DriveCopyProtocol.MSG_LIST, DriveCopyProtocol.listRequest(f), CloudCopyPolicy.LIST_TIMEOUT_MS)
                listings[f.toString()] = (outcome as? DriveCopyClient.Outcome.Reply)?.let { DriveCopyProtocol.readListing(it.data) }
            }
        } finally {
            copier.close()
        }
        try {
            UserDataReconciler.reconcile(context, emptyList(), io = PrelistedSidecarIo(UserSidecar.ioFactory(context), listings))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val errorClass = e.javaClass.simpleName
            AppLogger.w("CV:CatalogSeed", "The sidecar check after the seed failed ($errorClass); the queued names wait for the backfill")
        }
    }

    private fun seedPartWord(part: String): LibraryLines = when (part) {
        "walk" -> LibraryLines.WORD_WALK
        "device" -> LibraryLines.WORD_DEVICE
        "drive" -> LibraryLines.WORD_DRIVE
        SeedPlan.DRIVE_OFFLINE -> LibraryLines.WORD_DRIVE_OFFLINE
        else -> LibraryLines.WORD_PART_OTHER
    }

    /**
     * A part could not be read. Only a real failure is a counted try (the count is the seed's own, in catalog_meta, not WorkManager's
     * attempt count): a Drive part that was not tried for lack of a validated network just waits (round 3, R2-M1). The fifth counted
     * try records a give-up, which holds for 24 h, until the folder setting changes, or until a pull.
     */
    private suspend fun retryOrGiveUp(db: RecordingDatabase, folderKey: String, attempt: Int, parts: List<String>, inserted: Int = 0): Outcome {
        // An unreadable trash waits like an offline Drive: a persistent one must not use up the tries and end the seed (review M9).
        if (SeedPlan.TRASH_UNREADABLE in parts) return Outcome.RETRY
        if (parts.all { it == SeedPlan.DRIVE_OFFLINE }) {
            UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_SEED_WAITS_NETWORK, Arg.count(inserted)))
            return Outcome.RETRY
        }
        val tries = CatalogSeed.countTry(db)
        val last = tries >= CatalogSeedWorker.MAX_TRIES
        if (last) CatalogSeed.markGaveUp(db, folderKey)
        val partList = Arg.list(parts.map { LibraryWords.word(seedPartWord(it)) }, ListSep.COMMA_TIGHT)
        val maxTries = Arg.count(CatalogSeedWorker.MAX_TRIES)
        val nextRun = Arg.count(attempt + 1)
        val waitMinutes = Arg.count((CatalogSeedWorker.RETRY_MINUTES * (attempt + 1)).toInt())
        val unknownLine: SafeLine = if (last) {
            SafeLine.of(LibraryLines.CATALOG_SEED_PART_UNKNOWN_LAST, partList, Arg.count(inserted), Arg.count(tries), maxTries)
        } else {
            SafeLine.of(LibraryLines.CATALOG_SEED_PART_UNKNOWN_RETRY, partList, Arg.count(inserted), Arg.count(tries), maxTries, nextRun, waitMinutes)
        }
        UsbDebuggingEvents.record(context, unknownLine)
        return if (last) Outcome.GAVE_UP else Outcome.RETRY
    }

    companion object {
        const val BATCH = 200
    }
}

/**
 * G01's sidecar IO with the folder listings already made (in the copier, by the seed): [list] answers them, null for a folder that
 * could not be listed (UNCHECKED, as G01 treats it); every other call goes to [delegate].
 */
private class PrelistedSidecarIo(
    private val delegate: SidecarFolderIo,
    private val listings: Map<String, DriveCopyProtocol.Listing?>,
) : SidecarFolderIo by delegate {
    override fun list(folder: Uri): DriveCopyProtocol.Listing? = listings[folder.toString()]
}
