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
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.testing.IsolatedWorkManagerRule
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review N36: a periodic worker that returns retry runs on WorkManager's backoff (up to 5 h), not on its
 * schedule, so the nightly sweep must succeed and queue a separate one-time retry instead. One-time runs
 * keep returning retry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptionWorkerPeriodicTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val modelFile get() = File(
        com.baba.callvault.transcription.model.ModelRepository.modelsDir(context),
        com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT.fileName,
    )

    /** An installed model (a sparse file at the full size), so a run gets past the lasting-precondition exit to the gate (BabApps #576). */
    private fun installModel() {
        modelFile.parentFile?.mkdirs()
        java.io.RandomAccessFile(modelFile, "rw").use { it.setLength(com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT.sizeBytes) }
    }

    @org.junit.After
    fun restoreSeam() {
        modelFile.delete()
        TranscriptionWorker.isSummaryRunning = { com.baba.callvault.summary.SummaryEngine.isRunning }
        com.baba.callvault.server.DebugFaults.readForTest = null
        TranscriptionWorker.isNetworkMeteredOverride = null
        context.getSharedPreferences("cv_transcription_parked", Context.MODE_PRIVATE).edit().clear().commit()
        TranscriptionHolds.Listeners.resetForTest(context)
    }

    @Before
    fun setUp() {
        TranscriptionRunGate.reset()
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build()
        )
    }

    private fun run(vararg tags: String): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<TranscriptionWorker>(context).setTags(tags.toList()).build().doWork()
    }

    private fun retryInfos(): List<WorkInfo> =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(TranscriptionScheduler.SWEEP_RETRY_WORK_NAME).get()

    @Test
    fun a_periodic_run_that_must_wait_for_the_model_succeeds_and_queues_a_one_time_retry() {
        // No model is installed in the test, which is the retry path.
        val result = run(TranscriptionScheduler.TAG_PERIODIC)

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), retryInfos().map { it.state })
        assertFalse(retryInfos().single().tags.contains(TranscriptionScheduler.TAG_PERIODIC))
    }

    @Test
    fun a_one_time_run_that_must_wait_for_the_model_is_held_and_never_retries() {
        val result = run()

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(retryInfos().isEmpty())
        assertEquals(listOf(TranscriptionParking.HoldReason.MODEL), TranscriptionParking.all(context).map { it.holdReason })
    }

    @Test
    fun two_bad_nights_in_a_row_leave_one_queued_retry() {
        run(TranscriptionScheduler.TAG_PERIODIC)
        run(TranscriptionScheduler.TAG_PERIODIC)

        assertEquals(1, retryInfos().size)
    }

    @Test
    fun the_sweep_is_tagged_periodic_and_the_retry_is_not() {
        com.baba.callvault.data.AppPreferences(context)
            .setTranscriptionMode(com.baba.callvault.data.TranscriptionMode.AUTOMATIC)
        TranscriptionScheduler.apply(context)
        val sweep = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(TranscriptionScheduler.WORK_NAME).get().single()
        assertTrue(sweep.tags.contains(TranscriptionScheduler.TAG_PERIODIC))
        assertTrue(sweep.tags.contains(TranscriptionScheduler.TAG_RUN))
    }

    @Test
    fun the_worker_source_returns_retry_only_where_it_has_checked_for_periodic_work() {
        val source = File("src/main/java/com/baba/callvault/transcription/TranscriptionWorker.kt").readLines()
        val offenders = source.withIndex().filter { (i, line) ->
            val code = line.trim()
            code.contains("Result.retry()") && !code.startsWith("*") && !code.startsWith("//") &&
                !(code.contains("isPeriodic") || source[i - 1].contains("!isPeriodic"))
        }
        assertTrue("unguarded Result.retry() at lines ${offenders.map { it.index + 1 }}", offenders.isEmpty())
    }

    @Test
    fun an_after_call_run_defers_while_another_run_holds_the_gate() {
        installModel()
        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.TAP))

        val result = runBlocking {
            TestListenableWorkerBuilder<TranscriptionWorker>(context)
                .setInputData(androidx.work.workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to "call.ogg"))
                .build().doWork()
        }

        assertEquals(ListenableWorker.Result.retry(), result)
    }

    @Test
    fun a_finished_run_frees_the_gate() {
        run()
        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.AFTER_CALL))
    }

    @Test
    fun a_transcription_waits_while_a_summary_is_running() {
        installModel()
        TranscriptionWorker.isSummaryRunning = { true }

        assertEquals(ListenableWorker.Result.retry(), run())
        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.AFTER_CALL)) // no gate slot was taken
    }

    @Test
    fun the_nightly_run_waits_for_a_summary_without_returning_retry() {
        TranscriptionWorker.isSummaryRunning = { true }

        assertEquals(ListenableWorker.Result.success(), run(TranscriptionScheduler.TAG_PERIODIC))
        assertEquals(1, retryInfos().size)
    }

    @Test
    fun an_after_call_run_is_held_while_the_phone_is_severely_hot() {
        // G10-C §4.2: held (success, a HOT record the thermal listener releases), no longer a back-off retry.
        com.baba.callvault.server.DebugFaults.readForTest = { "tx_thermal=${android.os.PowerManager.THERMAL_STATUS_SEVERE}" }

        val result = runBlocking {
            TestListenableWorkerBuilder<TranscriptionWorker>(context)
                .setInputData(androidx.work.workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to "call.ogg"))
                .build().doWork()
        }

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(TranscriptionParking.HoldReason.HOT, TranscriptionParking.all(context).single().holdReason)
    }

    @Test
    fun a_tapped_run_ignores_heat() {
        com.baba.callvault.server.DebugFaults.readForTest = { "tx_thermal=${android.os.PowerManager.THERMAL_STATUS_CRITICAL}" }

        val result = runBlocking {
            TestListenableWorkerBuilder<TranscriptionWorker>(context)
                .setInputData(androidx.work.workDataOf(
                    TranscriptionWorker.KEY_DISPLAY_NAME to "call.ogg",
                    TranscriptionWorker.KEY_USER_REQUESTED to true,
                ))
                .build().doWork()
        }

        // No model in the test, so a run that was not held for heat ends held for the model (BabApps #576): success, and the hold is
        // the MODEL one, not a HOT one. It ends before the gate, so the gate is free.
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(TranscriptionParking.HoldReason.MODEL, TranscriptionParking.all(context).single().holdReason)
        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.AFTER_CALL))
    }

    @Test
    fun a_queued_cloud_run_does_not_upload_on_a_metered_network_once_mobile_data_is_turned_off() {
        val prefs = com.baba.callvault.data.AppPreferences(context)
        prefs.setTranscriptionService(com.baba.callvault.transcription.cloud.TranscriptionService.GROQ)
        prefs.setTranscriptionCloudMobileData(false)
        TranscriptionWorker.isNetworkMeteredOverride = { true }

        val result = runBlocking {
            TestListenableWorkerBuilder<TranscriptionWorker>(context)
                .setInputData(androidx.work.workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to "call.ogg"))
                .build().doWork()
        }

        // Not a back-off retry (up to 5 h late once the switch is on again): parked until Wi-Fi, see TranscriptionParkingTest.
        assertEquals(ListenableWorker.Result.success(), result)
    }

    @Test
    fun deferrals_do_not_spend_the_cloud_retry_budget() {
        installModel()
        // Six deferrals (another run is going) on one request...
        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.TAP))
        val worker = TestListenableWorkerBuilder<TranscriptionWorker>(context)
            .setInputData(androidx.work.workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to "call.ogg"))
            .build()
        repeat(6) { assertEquals(ListenableWorker.Result.retry(), runBlocking { worker.doWork() }) }

        val deferrals = TranscriptionDeferrals.count(context, worker.id)
        assertEquals(6, deferrals)
        // ...leave the budget as if WorkManager had counted none of them: attempt 7 is attempt 0.
        assertTrue(TranscriptionRouting.mayRetryCloud(TranscriptionDeferrals.realAttempts(6, deferrals)))
        assertEquals(0, TranscriptionDeferrals.realAttempts(6, deferrals))
        // Real failures still run out.
        assertFalse(TranscriptionRouting.mayRetryCloud(TranscriptionDeferrals.realAttempts(10, 6)))
    }
}
