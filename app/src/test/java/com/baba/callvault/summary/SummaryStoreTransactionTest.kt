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
import com.baba.callvault.data.transcripts.TagRepository
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.db.TextKind
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.DeleteStamps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
 * G10 §6.6 `SummaryStoreTransactionTest` (#321): the dismissed-tag read, the `(name, SUMMARY)` stamp check, the token check and
 * the upsert are one Room transaction; any failing stores nothing. Also the D row of `StampCheckTest` (a summary store with a
 * newer `(A, SUMMARY)` stamp stores nothing).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SummaryStoreTransactionTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = TranscriptDatabase.get(context)

    @Before
    fun setUp() {
        SummaryTestKit.reset(context)
        runBlocking { SummaryTestKit.giveTranscript(context, CALL) }
    }

    @After
    fun tearDown() = SummaryTestKit.reset(context)

    private fun runner(answer: String = SummaryTestKit.json("New", tags = listOf("invoice", "travel"))) =
        SummaryRunner(context, SummaryTestKit.FakeHost(answer = { answer }), wasAborted = { false })

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    @Test
    fun `a tag dismissed between the read and the upsert is still honoured`() = runBlocking {
        // The summary on screen offers "invoice"; the user dismisses it while the redo is being written.
        val old = CallSummary.parse(SummaryTestKit.json("Old", tags = listOf("invoice")))!!
        db.summaryDao().upsert(CallSummaryEntry(displayName = CALL, document = old.toJson(), model = SummaryTestKit.MODEL_ID, createdAt = 1L, searchText = old.searchableText()))
        SummaryRunner.beforeStore = {
            val dismissal = GlobalScope.launch(Dispatchers.IO) { TagRepository.dismissSuggestion(context, CALL, "invoice") }
            // Waits for it where nothing holds the store; inside the transaction it cannot land until the commit.
            withTimeoutOrNull(DISMISS_WAIT_MS) { dismissal.join() }
        }

        runner().run(CALL, SummaryTestKit.MODEL_ID, "/p", "en", now = 2L, requestSeq = 0L)

        // Whatever the order, the dismissal reaches the stored document.
        var stored: CallSummary? = null
        repeat(50) {
            stored = CallSummary.parse(db.summaryDao().summary(CALL)!!.document)
            if (stored?.intent == "New" && "invoice" in stored!!.dismissedTags) return@runBlocking
            kotlinx.coroutines.delay(20)
        }
        assertEquals("New", stored?.intent)
        assertTrue("the dismissal was lost: ${stored?.dismissedTags}", "invoice" in stored!!.dismissedTags)
    }

    @Test
    fun `a newer SUMMARY stamp stores nothing, one before the request does not block`() = runBlocking {
        DeleteStamps.reader = DeleteStamps.RoomReader
        val id = db.textDeleteDao().stamp(CALL, TextKind.SUMMARY, 1L)

        val blocked = runner()
        assertNull(blocked.run(CALL, SummaryTestKit.MODEL_ID, "/p", "en", now = 2L, requestSeq = id - 1))
        assertEquals(SummaryRunner.Outcome.STAMP_BLOCKED, blocked.outcome)
        assertNull(db.summaryDao().summary(CALL))

        val after = runner()
        after.run(CALL, SummaryTestKit.MODEL_ID, "/p", "en", now = 3L, requestSeq = id)
        assertEquals(SummaryRunner.Outcome.STORED, after.outcome)
    }

    @Test
    fun `an unreadable stamp read stores nothing and is resumable`() = runBlocking {
        DeleteStamps.reader = object : DeleteStamps.Reader {
            override suspend fun newestId(context: Context, name: String, kind: DeleteStamps.Kind): Long? = error("locked")
            override suspend fun maxId(context: Context): Long? = error("locked")
        }
        val r = runner()

        assertNull(r.run(CALL, SummaryTestKit.MODEL_ID, "/p", "en", now = 2L))
        assertEquals(SummaryRunner.Outcome.STORE_UNREAD, r.outcome)
        assertNull(db.summaryDao().summary(CALL))
    }

    @Test
    fun `a Stop landing after the dismissed read stores nothing`() = runBlocking {
        SummaryRunner.beforeStore = {
            com.baba.callvault.transcription.EngineRuns.snapshot().forEach { it.interrupt(com.baba.callvault.transcription.Interrupt.UserStop) }
        }
        val r = runner()

        assertNull(r.run(CALL, SummaryTestKit.MODEL_ID, "/p", "en", now = 2L))
        assertEquals(SummaryRunner.Outcome.INTERRUPTED, r.outcome)
        assertNull(db.summaryDao().summary(CALL))
    }

    @Test
    fun `a store that keeps failing ends after two generations, whatever kicks it between them`() = runBlocking {
        SummaryTestKit.present(CALL)
        SummaryWorker.modelPathOf = { _, _ -> "/not/read" }
        val host = SummaryTestKit.FakeHost()
        SummaryWorker.runnerFactory = { SummaryRunner(it, host) }
        SummaryRunner.beforeStore = { error("disk full") }

        val first = SummaryTestKit.worker(context, CALL)
        assertEquals(androidx.work.ListenableWorker.Result.retry(), first.doWork())
        val cause = com.baba.callvault.transcription.TranscriptionDeferrals.summaryLastCause(context, first.id)
        assertEquals(com.baba.callvault.transcription.TranscriptionDeferrals.Cause.STORE_WRITE_FAILED, cause)
        assertTrue(
            "a kick would restart a failing store",
            com.baba.callvault.transcription.TranscriptionKick.Reason.entries.none { cause in it.resolves },
        )
        // Even a REPLACE (a kick, a new work id) does not reset the count: the next failure is terminal.
        assertEquals(
            androidx.work.ListenableWorker.Result.failure(
                androidx.work.workDataOf(
                    SummaryWorker.KEY_ERROR to SummaryWorker.ERROR_NO_SUMMARY,
                    SummaryWorker.KEY_REASON to SummaryWorker.REASON_STORE_UNREADABLE,
                ),
            ),
            SummaryTestKit.worker(context, CALL).doWork(),
        )
        assertEquals("no third generation", 2, host.generates)
        assertNull(db.summaryDao().summary(CALL))

        // A stored summary clears the count (the user's tap is in SummaryUniqueWorkTest).
        SummaryStoreFailures.clearForTest(context)
        SummaryStoreFailures.record(context, CALL)
        SummaryRunner.beforeStore = {}
        assertEquals(androidx.work.ListenableWorker.Result.success(), SummaryTestKit.worker(context, CALL).doWork())
        assertEquals("the count was not reset by the stored summary", 1, SummaryStoreFailures.record(context, CALL))
    }

    private companion object {
        const val CALL = "call.ogg"
        const val DISMISS_WAIT_MS = 1_000L
    }
}
