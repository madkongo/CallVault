/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.EngineRuns
import com.baba.callvault.transcription.Interrupt
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.transcription.TranscriptionDeferrals
import com.baba.callvault.transcription.YieldReason
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Summaries (D) `SummaryYieldTest` (M4): a yield during a summary stores nothing, and the worker retries (a YIELD
 * deferral, kicked on call end), through the real worker and runner with a fake model.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SummaryYieldTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        SummaryTestKit.reset(context)
        SummaryTestKit.present(CALL)
        SummaryWorker.modelPathOf = { _, _ -> "/not/read" }
    }

    @After
    fun tearDown() = SummaryTestKit.reset(context)

    private fun yieldNow() {
        EngineRuns.snapshot().filter { it.kind == RunKind.SUMMARY }.forEach { it.interrupt(Interrupt.Yield(YieldReason.CALL)) }
    }

    @Test
    fun `a yield during chunk 2's generate stores nothing, and the worker retries`() = runBlocking {
        // Four chunks plus a merge: the yield lands inside the second generate.
        SummaryTestKit.giveTranscript(context, CALL, List(4) { "z".repeat(SummaryChunking.DEFAULT_MAX_CHARS / 2) })
        val host = SummaryTestKit.FakeHost(onGenerate = { if (it == 1) yieldNow() })
        SummaryWorker.runnerFactory = { SummaryRunner(it, host) }
        val worker = SummaryTestKit.worker(context, CALL)

        assertEquals(ListenableWorker.Result.retry(), worker.doWork())

        assertNull(TranscriptDatabase.get(context).summaryDao().summary(CALL))
        assertEquals("no generate after the interrupted one", 2, host.generates)
        assertEquals(TranscriptionDeferrals.Cause.YIELD, TranscriptionDeferrals.summaryLastCause(context, worker.id))
    }

    @Test
    fun `a yield before the upsert stores nothing`() = runBlocking {
        SummaryTestKit.giveTranscript(context, CALL)
        SummaryWorker.runnerFactory = { SummaryRunner(it, SummaryTestKit.FakeHost()) }
        SummaryRunner.beforeStore = { yieldNow() }
        val worker = SummaryTestKit.worker(context, CALL)

        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        assertNull(TranscriptDatabase.get(context).summaryDao().summary(CALL))
    }

    private companion object {
        const val CALL = "call.ogg"
    }
}
