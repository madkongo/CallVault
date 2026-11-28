/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.services.recording.WaitingCallSteps
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.io.File
import java.util.concurrent.TimeUnit

/** Runs [WaitingPublisher] on the phone (review N5). Scheduled when a call is kept, a folder is chosen, or the folder is found usable. */
class WaitingRecordingsWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        val attempts = app.getSharedPreferences(PUBLISH_PREFS, Context.MODE_PRIVATE)
        runCatching {
            WaitingPublisher.runExclusive(
                env = { PhoneEnv(app) },
                notes = { WaitingRecordings.dirOrNull(app)?.listFiles().orEmpty().toList() },
                ignoreCallState = WaitingPolicy::ignoreCallState,
                attempt = { attempts.getInt(KEY_ATTEMPT, 0) },
                after = { result ->
                    // Under the run lock: read, decide and schedule as one step, so no older run's retry overtakes it.
                    val attempt = attempts.getInt(KEY_ATTEMPT, 0)
                    attempts.edit().putInt(KEY_ATTEMPT, WaitingPolicy.attemptAfterRun(attempt, result.retryLater)).apply()
                    if (result.saved > 0) FolderProtection.onWaitingSaved(app, result.saved)
                    // Backing off, and stopping after a while (S6): the next app start, Home visit, folder check or call
                    // starts again, with the count starting again.
                    if (result.retryLater) {
                        if (WaitingPolicy.shouldRetry(attempt)) scheduleRetry(app, WaitingPolicy.retryDelayMs(attempt))
                        else AppLogger.w(TAG, "Still cannot save the waiting calls after $attempt retries; stopping until the next trigger, count reset")
                    }
                },
            )
        }.onFailure { AppLogger.e(TAG, "Saving waiting calls failed: ${it.message}", it) }
        return Result.success()
    }

    private class PhoneEnv(private val context: Context) : WaitingPublisher.Env {
        private val folder: Uri? = AppPreferences(context).getRecordingFolderUri()
        override val files: List<File> = WaitingRecordings.files(context)
        override val now: Long = System.currentTimeMillis()
        override val stagingDir: File? get() = SafHelper.stagingDirOrNull(context)

        override fun folderProblem(): String? = SafHelper.folderProblem(context, folder).also { problem ->
            if (problem != null) AppLogger.i(TAG, "${files.size} call(s) waiting; the recording folder is still not usable: $problem")
        }

        override fun callActive(): Boolean = PhoneCallState.isCallUp(context)

        /**
         * Saves through the hidden staging name and a rename (G16 §2.4, #346), never deleting or trusting a document that is not
         * provably ours: a first attempt never adopts anything (a taken name gets the provider's next free one); a resume (a
         * token in this file's note, written durably by an earlier attempt) adopts only its own earlier save, on size and content
         * key (r3 N2). The private copy is removed by the caller only after this returns a document.
         */
        override fun publish(file: File, name: String, mimeType: String): Pair<Uri, String>? {
            val target = folder ?: return null
            val tokenToNote = SafPublish.noteCallbacks(file, durable = true)
            val result = SafPublish.publish(
                context, target, name, mimeType, file, StagingRegister.Caller.WAITING, durable = true,
                resume = SafPublish.tokenOf(file), onCreated = tokenToNote, onRenamed = tokenToNote,
                shouldStop = { com.baba.callvault.system.storage.repair.CutOffRepairWorker.callUp(context) },
                keyFailures = SafPublish.keyFailuresOf(file), onKeyUnknown = SafPublish.countKeyFailure(file, durable = true),
            ) ?: return null
            val uri = Uri.parse(result.uri)
            if (result.name != name) AppLogger.w(TAG, "The folder named the waiting call differently (a clash); using the provider's name")
            return uri to WaitingPublisher.nameFromProvider(result.name, name)
        }

        override suspend fun beforeCatalog(name: String, uri: Uri, mimeType: String, note: WaitingNote): Boolean {
            WaitingCallSteps.writeDetails(context, name, note)
            return AfterCallDecision.tryHold(context, name, uri, mimeType, isVoip = note.extras?.isVoip ?: false)
        }

        @LegacyAlwaysOnLine
        override suspend fun catalog(name: String, uri: Uri, bytes: Long, startedAt: Long): Throwable? =
            RecordingCatalog.recordLocalReporting(context, name, uri, bytes, startedAt, com.baba.callvault.data.recordings.db.RecordingOrigin.WAITING)

        /** The one after-save step (G16 §2.1), the same for a finished and a cut-off waiting call. */
        override suspend fun afterSaved(saved: SavedCallSteps.Saved) {
            SavedCallSteps.afterSaved(context, saved)
        }

        override fun enqueueRepair(file: File): String? = com.baba.callvault.system.storage.repair.CutOffRepairWorker.enqueue(context, file)


        @LegacyAlwaysOnLine
        override fun record(line: String) = CallEndLog.record(context, line)

    }

    companion object {
        private const val TAG = "CV:WaitingPublish"
        private const val PERIODIC_NAME = "recording_folder_watch"

        private const val PUBLISH_PREFS = "waiting_publish"
        private const val KEY_ATTEMPT = "attempt"

        private const val WATCH_PREFS = "recording_folder_watch"
        private const val KEY_WATCH_PERIOD = "period_minutes"

        /** Saves the waiting calls soon. Queued after a run in progress, never instead of it. */
        /** Saves the waiting calls now, replacing a pending backed-off retry (F4). */
        fun schedule(context: Context) = enqueue(context, delayMs = 0L, fresh = true)

        private fun scheduleRetry(context: Context, delayMs: Long) = enqueue(context, delayMs, fresh = false)

        private fun enqueue(context: Context, delayMs: Long, fresh: Boolean) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<WaitingRecordingsWorker>()
                    .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(WaitingPolicy.workName(fresh), WaitingPolicy.workPolicy(fresh), request)
            }.onFailure { AppLogger.w(TAG, "Could not schedule saving the waiting calls: ${it.message}") }
        }

        /**
         * Keeps the periodic folder check only while [FolderWatchPlan] says it is needed, at its period; cancels it
         * otherwise. Re-applied only when the period changes, so calling it often costs one preference read.
         */
        fun applyWatch(context: Context) {
            runCatching {
                val period = FolderWatchPlan.periodFor(context)
                val prefs = context.getSharedPreferences(WATCH_PREFS, Context.MODE_PRIVATE)
                val applied = prefs.getLong(KEY_WATCH_PERIOD, -1L)
                if (applied == (period ?: 0L)) return@runCatching
                val work = WorkManager.getInstance(context)
                if (period == null) {
                    work.cancelUniqueWork(PERIODIC_NAME)
                } else {
                    val request = PeriodicWorkRequestBuilder<FolderWatchWorker>(period, TimeUnit.MINUTES).build()
                    work.enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
                }
                prefs.edit().putLong(KEY_WATCH_PERIOD, period ?: 0L).apply()
                AppLogger.i(TAG, "Periodic folder check: ${period?.let { "every $it min" } ?: "off"}")
            }.onFailure { AppLogger.w(TAG, "Could not set the periodic folder check: ${it.message}") }
        }
    }
}

/** The periodic folder check, only while [FolderWatchPlan] needs one (review C98, 2026-11-20). Skipped during a call. */
class FolderWatchWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (!CallGuard.shouldSkip(applicationContext, "periodic")) RecordingFolderCheck.checkNow(applicationContext, "periodic")
        return Result.success()
    }
}
