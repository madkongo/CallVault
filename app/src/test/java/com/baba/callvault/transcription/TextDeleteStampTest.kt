/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.LibraryTextDeleter
import com.baba.callvault.data.transcripts.TextDeleteTestKit
import com.baba.callvault.data.transcripts.TranscribeAgainBackup
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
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
 * G11-A2 §8 `TextDeleteStampTest` (with G10's verify; the SummaryRunner rows are G10-D's, brief correction 1): the real
 * [LibraryTextDeleter] transaction during a real [TranscriptionRunner] run, compared through the real Room stamps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TextDeleteStampTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = TranscriptDatabase.get(context)
    private val dao get() = db.transcriptDao()

    @Before
    fun setUp() = runBlocking<Unit> {
        FakeNativeAbort.install()
        dao.allTranscripts().forEach { dao.deleteFor(it.displayName) }
        db.summaryDao().deleteFor(NAME)
        TextDeleteTestKit.reset(context)
        DeleteStamps.reader = DeleteStamps.RoomReader
        LibraryTextDeleter.enqueueWorker = { _, _ -> }
        LibraryTextDeleter.cancels = LibraryTextDeleter.Cancels({ _, _ -> }, { _, _ -> })
        context.getSharedPreferences("cv_transcribe_again", Context.MODE_PRIVATE).edit().clear().commit()
        RecordingCatalog.recordLocal(context, NAME, "content://local/$NAME".toUri(), 10L, 100L, origin = RecordingOrigin.RECORDED)
    }

    @After
    fun tearDown() = runBlocking<Unit> {
        dao.allTranscripts().forEach { dao.deleteFor(it.displayName) }
        db.summaryDao().deleteFor(NAME)
        RecordingCatalog.removeName(context, NAME, CascadeReason.USER_DELETE)
        TextDeleteTestKit.reset(context)
        EngineRuns.clearForTest()
        context.getSharedPreferences("cv_transcribe_again", Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** A finished transcript being transcribed again: the row QUEUED, the old words, the finished row kept aside (#72). */
    private suspend fun redoInProgress() {
        dao.upsertTranscript(TranscriptEntry(NAME, TranscriptState.DONE, "m", "he", 5L, null))
        dao.replaceSegments(NAME, listOf(TranscriptSegmentEntry(displayName = NAME, startMs = 0, endMs = 1, text = "old words")))
        TranscribeAgainBackup.save(context, dao.findTranscript(NAME)!!)
        dao.upsertTranscript(TranscriptEntry(NAME, TranscriptState.QUEUED, updatedAt = 6L))
    }

    private suspend fun requestedNow() = RunRequest(RunKind.TAP, requestSeq = DeleteStamps.requestSeqNow(context).seq)

    private suspend fun runWhile(request: RunRequest, during: suspend () -> Unit) =
        TranscriptionRunner(context, audioDurationMs = { 60_000L }, onFinished = { _, _ -> }) { _, _, _, _, _, _, _ ->
            during(); listOf(TranscriptSegment(0, 1000, "new words"))
        }.runBatch("small-q5_1", "/models/small.bin", "he", listOf(NAME), request = request)

    @Test
    fun `a transcription claimed before a TRANSCRIPT stamp stores nothing and restores no backup`() = runBlocking {
        redoInProgress()
        val request = requestedNow()

        // The user deletes the text from the Transcripts page while the redo decodes (L4g: the delete commits just before the store).
        runWhile(request) { LibraryTextDeleter.deleteNow(context, listOf(NAME), LibraryRowActions.Page.Transcripts, seq = 1L) }

        assertNull("deleted text came back, or the backup was restored", dao.findTranscript(NAME))
        assertEquals(emptyList<String>(), dao.segmentsFor(NAME).map { it.text })
        assertNull(TranscribeAgainBackup.peek(context, NAME))
    }

    @Test
    fun `R2-H1 - a summary delete during a running Transcribe again - the run stores, and the summary stays deleted`() = runBlocking {
        redoInProgress()
        db.summaryDao().upsert(CallSummaryEntry(displayName = NAME, document = """{"intent":"x","summary":"y","keyPoints":[],"decisions":[],"actionItems":[],"keyFacts":[]}""", searchText = "x", model = "m", createdAt = 1L))
        val request = requestedNow()
        var backupDuringRun: TranscriptEntry? = null

        runWhile(request) {
            LibraryTextDeleter.deleteNow(context, listOf(NAME), LibraryRowActions.Page.Summaries, seq = 1L)
            backupDuringRun = TranscribeAgainBackup.peek(context, NAME)
        }

        assertEquals("the summary delete touched the transcription's backup", 5L, backupDuringRun?.updatedAt)
        assertEquals(TranscriptState.DONE, dao.findTranscript(NAME)?.state)
        assertEquals(listOf("new words"), dao.segmentsFor(NAME).map { it.text })
        assertNull(db.summaryDao().summary(NAME))
    }

    @Test
    fun `L3 - a wall-clock change between the request and the delete makes no difference (sequence comparison)`() = runBlocking {
        redoInProgress()
        val request = requestedNow()
        // The phone's clock is set back a year before the delete: the stamp's createdAt is older than the request, its id is not.
        LibraryTextDeleter.clock = { 1_000L }

        runWhile(request) { LibraryTextDeleter.deleteNow(context, listOf(NAME), LibraryRowActions.Page.Transcripts, seq = 1L) }

        assertNull(dao.findTranscript(NAME))
    }

    private companion object {
        const val NAME = "redo.ogg"
    }
}
