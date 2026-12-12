/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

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
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.DeleteStamps
import com.baba.callvault.transcription.EngineRuns
import com.baba.callvault.transcription.RenameForwarding
import com.baba.callvault.transcription.RunYield
import com.baba.callvault.transcription.TranscriptionDeferrals
import com.baba.callvault.transcription.TranscriptionKick
import com.baba.callvault.transcription.TranscriptionWorkList
import java.util.UUID

/**
 * The shared set-up and the full reset for the G10-D summary tests (FIXER-RULES test isolation): every static, store and seam
 * these tests touch is put back in [reset]; the WorkManager and the databases are owned by each test's isolation rules.
 */
internal object SummaryTestKit {

    const val MODEL_ID = "gemma-4-e2b-it-q4_k_m"

    /** What the scripted stand-in for [SummaryWorker] does on each run (only the kick's bookkeeping matters to it). */
    enum class Outcome { DEFER_PERMIT, REAL_FAILURE, SUCCESS, FAIL }

    class Script {
        val runs = mutableListOf<Pair<UUID, Data>>()
        val attempts = mutableListOf<Int>()
        var next: (attempt: Int) -> Outcome = { Outcome.DEFER_PERMIT }
        /** Per recording, when set: wins over [next]. */
        var byName: ((name: String, attempt: Int) -> Outcome)? = null

        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
                if (workerClassName == SummaryWorker::class.java.name) Scripted(appContext, workerParameters, this@Script) else null
        }
    }

    /** Runs in place of [SummaryWorker]: the same request, tags and inputs, and the worker's own deferral bookkeeping. */
    class Scripted(context: Context, params: WorkerParameters, private val script: Script) : Worker(context, params) {
        override fun doWork(): Result {
            script.runs += id to inputData
            script.attempts += runAttemptCount
            val name = inputData.getString(SummaryWorker.KEY_DISPLAY_NAME).orEmpty()
            val outcome = script.byName?.invoke(name, runAttemptCount) ?: script.next(runAttemptCount)
            return when (outcome) {
                Outcome.DEFER_PERMIT -> Result.retry().also {
                    TranscriptionDeferrals.recordSummary(applicationContext, id, TranscriptionDeferrals.Cause.PERMIT)
                }
                Outcome.REAL_FAILURE -> Result.retry()
                Outcome.SUCCESS -> Result.success().also { TranscriptionDeferrals.clearSummary(applicationContext, id) }
                Outcome.FAIL -> Result.failure().also { TranscriptionDeferrals.clearSummary(applicationContext, id) }
            }
        }
    }

    fun startWorkManager(rule: IsolatedWorkManagerRule, script: Script? = null) {
        rule.start(
            Configuration.Builder()
                .setMinimumLoggingLevel(Log.DEBUG)
                .setExecutor(SynchronousExecutor())
                .apply { script?.let { setWorkerFactory(it.factory) } }
                .build(),
        )
    }

    fun infos(context: Context, name: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(SummaryScheduler.workNameFor(name)).get()

    /** A model that answers each generate with [answer] (0-based call index), after [onGenerate] ran. */
    class FakeHost(
        private val onGenerate: (index: Int) -> Unit = {},
        private val answer: (index: Int) -> String = { json("A call") },
    ) : SummaryModelHost {
        var generates = 0
        override suspend fun run(modelPath: String, block: suspend (SummarySession) -> CallSummary?): CallSummary? =
            block { _, _, _ ->
                val i = generates++
                onGenerate(i)
                answer(i)
            }
    }

    fun json(intent: String, tags: List<String> = emptyList()) = """
        {"intent":"$intent","summary":"Something was said.","keyPoints":[],
         "decisions":[],"actionItems":[],"keyFacts":[],"tags":[${tags.joinToString(",") { "\"$it\"" }}]}
    """.trimIndent()

    /** A finished transcript of [words] for [name]; one segment per word group, a second apart. */
    suspend fun giveTranscript(context: Context, name: String, words: List<String> = listOf("hello there", "about the invoice")) {
        val dao = TranscriptDatabase.get(context).transcriptDao()
        dao.upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, MODEL_ID, "en", 0L, null))
        dao.replaceSegments(name, words.mapIndexed { i, text -> TranscriptSegmentEntry(displayName = name, startMs = i * 1000L, endMs = (i + 1) * 1000L, text = text, speaker = null) })
    }

    /** The real worker for [name], as WorkManager would start it, with a request sequence. */
    fun worker(context: Context, name: String, requestSeq: Long? = null, unread: Boolean = false, id: UUID = UUID.randomUUID()): SummaryWorker =
        TestListenableWorkerBuilder<SummaryWorker>(context)
            .setId(id)
            .setInputData(
                workDataOf(
                    SummaryWorker.KEY_DISPLAY_NAME to name,
                    SummaryWorker.KEY_MODEL_ID to MODEL_ID,
                    SummaryWorker.KEY_REQUEST_SEQ to requestSeq,
                    SummaryWorker.KEY_REQUEST_SEQ_UNREAD to unread,
                ),
            )
            .build()

    fun present(vararg names: String) {
        RenameForwarding.catalogContains = { _, n -> n in names }
    }

    fun reset(context: Context) {
        SummaryWorker.resetForTest()
        // A test's foreground start counts as settled at once; the settle tests set their own.
        com.baba.callvault.utils.ForegroundPromotion.isShown = { _, _ -> true }
        SummaryRunner.resetForTest()
        SummaryScheduler.resetForTest()
        SummaryStoreFailures.clearForTest(context)
        TranscriptionKick.uninstallForTest()
        EngineRuns.clearForTest()
        TranscriptionWorkList.unreadForTest = false
        RenameForwarding.catalogContains = RenameForwarding.defaultCatalogContains
        RunYield.reader = RunYield::readPlatform
        DeleteStamps.reader = null
        listOf("cv_transcription_deferrals", RenameForwarding.FILE, "cv_yield_mode_only")
            .forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
    }
}
