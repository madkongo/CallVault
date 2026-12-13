/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.workDataOf
import com.baba.callvault.data.transcripts.db.TextKind
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.services.recording.CallActivity.AudioModeRead
import com.baba.callvault.services.recording.CallActivity.CallSignals
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.DeleteStamps
import com.baba.callvault.transcription.HeavyModelPermit
import com.baba.callvault.transcription.RunEngine
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.transcription.RunToken
import com.baba.callvault.transcription.RunYield
import com.baba.callvault.transcription.TranscriptionDeferrals
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Summaries (D) `SummaryWorkerOrderTest` (§6.1, N2-133, #261): every check before `setForeground`, in order. Runs the
 * real [SummaryWorker] (WorkManager's own test builder) with a fake model; the foreground hook says when the notification
 * would be posted. Also the D rows of `InterruptKindsTest` (a summary-only delete ends as no-summary, never "recording gone")
 * and of `StampCheckTest` (a summary requested before a SUMMARY stamp is not run).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SummaryWorkerOrderTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var foregrounds = 0
    private val host = SummaryTestKit.FakeHost()

    @Before
    fun setUp() {
        SummaryTestKit.reset(context)
        SummaryTestKit.present(CALL)
        SummaryWorker.foregroundHook = { foregrounds++ }
        SummaryWorker.modelPathOf = { _, _ -> "/not/read" }
        SummaryWorker.runnerFactory = { SummaryRunner(it, host) }
        runBlocking { SummaryTestKit.giveTranscript(context, CALL) }
    }

    @After
    fun tearDown() = SummaryTestKit.reset(context)

    private fun count(id: java.util.UUID) = TranscriptionDeferrals.summaryCountOrNull(context, id)

    @Test
    fun `a permit held by a transcription defers before the notification, as a PERMIT deferral`() = runBlocking {
        val holder = RunToken(RunKind.SWEEP, "other.ogg", RunEngine.ON_DEVICE)
        check(HeavyModelPermit.tryAcquire(holder))
        try {
            val worker = SummaryTestKit.worker(context, CALL)
            assertEquals(ListenableWorker.Result.retry(), worker.doWork())
            assertEquals("the notification was posted for a summary that could not run", 0, foregrounds)
            assertEquals(1, count(worker.id))
            assertEquals(TranscriptionDeferrals.Cause.PERMIT, TranscriptionDeferrals.summaryLastCause(context, worker.id))
            assertEquals(0, host.generates)
        } finally {
            HeavyModelPermit.release(holder)
        }
    }

    @Test
    fun `a permit freed between the check and the deferral asks for one more kick`() = runBlocking {
        val reasons = mutableListOf<com.baba.callvault.transcription.TranscriptionKick.Reason>()
        com.baba.callvault.transcription.TranscriptionKick.requester = { _, reason, _ -> reasons += reason }
        val holder = RunToken(RunKind.SWEEP, "other.ogg", RunEngine.ON_DEVICE)
        check(HeavyModelPermit.tryAcquire(holder))
        SummaryWorker.afterPermitCheck = { HeavyModelPermit.release(holder) }

        assertEquals(ListenableWorker.Result.retry(), SummaryTestKit.worker(context, CALL).doWork())

        assertEquals(listOf(com.baba.callvault.transcription.TranscriptionKick.Reason.PERMIT_RELEASE), reasons)
    }

    @Test
    fun `a missing model is terminal, never a retry`() = runBlocking {
        SummaryWorker.modelPathOf = { _, _ -> null }
        val worker = SummaryTestKit.worker(context, CALL)

        assertEquals(
            ListenableWorker.Result.failure(workDataOf(SummaryWorker.KEY_ERROR to SummaryWorker.ERROR_MODEL_MISSING)),
            worker.doWork(),
        )
        assertEquals(0, foregrounds)
    }

    @Test
    fun `a call defers before the notification, as a YIELD deferral`() = runBlocking {
        RunYield.reader = { _, _ ->
            RunYield.Reading(
                CallSignals(true, false, AudioModeRead.NOT_NORMAL, false, false, false, false),
                PowerManager.THERMAL_STATUS_NONE, false, true, 1, 0L,
            )
        }
        val worker = SummaryTestKit.worker(context, CALL)

        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        assertEquals(0, foregrounds)
        assertEquals(TranscriptionDeferrals.Cause.YIELD, TranscriptionDeferrals.summaryLastCause(context, worker.id))
    }

    @Test
    fun `a foreground start that is deferred defers the summary as a retry, before the model is loaded`() = runBlocking {
        var now = 0L
        com.baba.callvault.utils.ForegroundPromotion.clock = { now += 400L; now }
        com.baba.callvault.utils.ForegroundPromotion.serviceUp = { true }
        try {
            val worker = SummaryTestKit.worker(context, CALL)

            assertEquals(ListenableWorker.Result.retry(), worker.doWork())

            assertEquals("the summary was generated behind a deferred start", 0, host.generates)
            assertEquals(TranscriptionDeferrals.Cause.SYSTEM_STOP, TranscriptionDeferrals.summaryLastCause(context, worker.id))
        } finally {
            com.baba.callvault.utils.ForegroundPromotion.resetForTest()
        }
    }

    @Test
    fun `a summary that ends at once holds its return until the foreground start has settled`() = runBlocking {
        val asked = mutableListOf<Int>()
        com.baba.callvault.utils.ForegroundPromotion.isShown = { _, id -> asked += id; asked.size >= 3 }
        val worker = SummaryTestKit.worker(context, CALL)

        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertTrue("returned before the notification was seen: $asked", asked.size >= 3)
        assertEquals(setOf(com.baba.callvault.transcription.HeavyWorkNotification.SUMMARY_NOTIFICATION_ID), asked.toSet())
    }

    @Test
    fun `all clear posts the notification once and stores the summary`() = runBlocking {
        val worker = SummaryTestKit.worker(context, CALL)

        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertEquals(1, foregrounds)
        assertEquals("A call", CallSummary.parse(TranscriptDatabase.get(context).summaryDao().summary(CALL)!!.document)?.intent)
    }

    @Test
    fun `a recording that is gone, with no transcript, fails as recording-gone before anything`() = runBlocking {
        SummaryTestKit.present()
        val worker = SummaryTestKit.worker(context, "gone.ogg")

        assertEquals(
            ListenableWorker.Result.failure(workDataOf(SummaryWorker.KEY_ERROR to SummaryWorker.ERROR_RECORDING_GONE)),
            worker.doWork(),
        )
        assertEquals(0, foregrounds)
    }

    @Test
    fun `a request flagged UNREAD is not run, and says tap again`() = runBlocking {
        val worker = SummaryTestKit.worker(context, CALL, unread = true)

        assertEquals(
            ListenableWorker.Result.failure(
                workDataOf(SummaryWorker.KEY_ERROR to SummaryWorker.ERROR_NO_SUMMARY, SummaryWorker.KEY_REASON to SummaryWorker.REASON_UNCONFIRMED),
            ),
            worker.doWork(),
        )
        assertEquals(0, host.generates)
    }

    @Test
    fun `a SUMMARY stamp newer than the request is not run, a request after it runs`() = runBlocking {
        DeleteStamps.reader = DeleteStamps.RoomReader
        val id = TranscriptDatabase.get(context).textDeleteDao().stamp(CALL, TextKind.SUMMARY, 1L)

        val before = SummaryTestKit.worker(context, CALL, requestSeq = id - 1)
        assertEquals(
            ListenableWorker.Result.failure(
                workDataOf(SummaryWorker.KEY_ERROR to SummaryWorker.ERROR_NO_SUMMARY, SummaryWorker.KEY_REASON to SummaryWorker.REASON_DELETED_AFTER_REQUEST),
            ),
            before.doWork(),
        )
        assertEquals(0, host.generates)
        assertEquals(ListenableWorker.Result.success(), SummaryTestKit.worker(context, CALL, requestSeq = id).doWork())
    }

    @Test
    fun `a summary-only delete during the run ends as no-summary, never recording gone`() = runBlocking {
        val deleting = SummaryTestKit.FakeHost(onGenerate = { SummaryControl.cancelFor(context, listOf(CALL)) })
        SummaryWorker.runnerFactory = { SummaryRunner(it, deleting) }
        val worker = SummaryTestKit.worker(context, CALL)

        assertEquals(
            ListenableWorker.Result.failure(
                workDataOf(SummaryWorker.KEY_ERROR to SummaryWorker.ERROR_NO_SUMMARY, SummaryWorker.KEY_REASON to SummaryWorker.REASON_SUMMARY_DELETED),
            ),
            worker.doWork(),
        )
        assertNull(TranscriptDatabase.get(context).summaryDao().summary(CALL))
    }

    private companion object {
        const val CALL = "call.ogg"
    }
}
