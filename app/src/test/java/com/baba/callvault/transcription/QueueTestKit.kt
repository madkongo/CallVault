/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.util.Log
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedWorkManagerRule
import java.util.UUID
import kotlinx.coroutines.runBlocking

/**
 * The shared set-up and the full reset for the G10-B queue tests (FIXER-RULES test isolation): every static, store and
 * the test WorkManager these tests touch are put back in [reset], so no class leaks into the next one in the same JVM.
 */
internal object QueueTestKit {

    /** What the scripted stand-in for [TranscriptionWorker] does on each run. */
    enum class Outcome { DEFER, REAL_FAILURE, SUCCESS }

    /**
     * Runs in place of [TranscriptionWorker] (same request, same tags and inputs): records each run's inputs and does the
     * worker's own retry bookkeeping, a deferral counted with its cause (`retryLater(reason, cause)`) or a real failure not
     * counted (`retryLater("a passing cloud failure", cause = null)`, the 429 path).
     */
    class Script {
        val runs = mutableListOf<Pair<UUID, Data>>()
        /** The cause a DEFER records (the worker's `retryLater(reason, cause)`). */
        var cause: TranscriptionDeferrals.Cause = TranscriptionDeferrals.Cause.BUSY
        /** Run inside the run gate, as a real run that defers after `tryEnter` does: its leave fires the kick hook. */
        var insideGate: Boolean = false
        /** The `runAttemptCount` each run was started with: 0 is a fresh back-off. */
        val attempts = mutableListOf<Int>()
        var next: (attempt: Int) -> Outcome = { Outcome.DEFER }

        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
                if (workerClassName == TranscriptionWorker::class.java.name) Scripted(appContext, workerParameters, this@Script) else null
        }
    }

    class Scripted(context: Context, params: WorkerParameters, private val script: Script) : Worker(context, params) {
        override fun doWork(): Result {
            script.runs += id to inputData
            script.attempts += runAttemptCount
            if (script.insideGate) TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.TAP, id)
            try {
                return when (script.next(runAttemptCount)) {
                    Outcome.DEFER -> Result.retry().also { TranscriptionDeferrals.record(applicationContext, id, script.cause) }
                    Outcome.REAL_FAILURE -> Result.retry()
                    Outcome.SUCCESS -> Result.success().also { TranscriptionDeferrals.clear(applicationContext, id) }
                }
            } finally {
                if (script.insideGate) TranscriptionRunGate.leave(TranscriptionRunGate.Kind.TAP, id)
            }
        }
    }

    /** A fresh test WorkManager for this test, owned by its [rule] (BabApps #470), running [script] in place of the worker. */
    fun startWorkManager(rule: IsolatedWorkManagerRule, script: Script? = null) {
        rule.start(
            Configuration.Builder()
                .setMinimumLoggingLevel(Log.DEBUG)
                .setExecutor(SynchronousExecutor())
                .apply { script?.let { setWorkerFactory(it.factory) } }
                .build(),
        )
    }

    fun infos(context: Context, unique: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(unique).get()

    fun tapInfos(context: Context, name: String) = infos(context, TranscriptionControl.TAP_WORK_PREFIX + name)

    fun afterCallInfos(context: Context, name: String) = infos(context, TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + name)

    fun timeline(context: Context): String = UsbDebuggingEvents.readForReport(context).orEmpty()

    /** Everything the G10-B tests can leave behind: work, statics, prefs files and rows. */
    fun reset(context: Context, rows: Collection<String> = emptyList(), catalogued: Collection<String> = emptyList()) {
        // A mode-change cancel that apply() started must not outlive the test and act on the next class's work.
        runBlocking { TranscriptionScheduler.afterCallCancel?.join() }
        // The WorkManager itself is cancelled and dropped by each test's IsolatedWorkManagerRule.
        TranscriptionWorkList.unreadForTest = false
        com.baba.callvault.utils.ForegroundPromotion.isShown = { _, _ -> true }
        TranscriptionKick.uninstallForTest()
        ModelHoldLog.resetForTest(context)
        EngineRuns.clearForTest()
        TranscriptionRunGate.reset()
        TranscriptionInFlight.releaseAll()
        RenameForwarding.catalogContains = RenameForwarding.defaultCatalogContains
        LegacyTranscriptionWork.versionCode = { com.baba.callvault.BuildConfig.VERSION_CODE }
        TranscriptionWorker.afterCallSimSkip = AfterCallSimGate::skipTranscription
        TranscriptionWorker.isSummaryRunning = { com.baba.callvault.summary.SummaryEngine.isRunning }
        TranscriptionScheduler.afterCallCancel = null
        TranscriptionKick.beforeReplace = {}
        TranscriptionKick.storeReads = { _, _ -> true }
        com.baba.callvault.server.DebugFaults.readForTest = null
        listOf("cv_transcription_deferrals", RenameForwarding.FILE, "cv_transcription_parked", "cv_transcription_legacy", ModelWaitingNotice.FILE)
            .forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.MANUAL)
        AppPreferences(context).setTranscriptionRequiresCharging(false)
        runBlocking {
            if (TranscriptDatabase.exists(context)) rows.forEach { TranscriptDatabase.get(context).transcriptDao().deleteFor(it) }
            catalogued.forEach { RecordingCatalog.removeName(context, it, CascadeReason.USER_DELETE) }
        }
    }
}
