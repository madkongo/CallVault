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
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.data.merge.MergeMetadata
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.LibraryTextDeleter
import com.baba.callvault.data.transcripts.TextDeleteTestKit
import com.baba.callvault.data.transcripts.TranscriptRekey
import com.baba.callvault.data.transcripts.TranscriptRepository
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.transcription.QueueTestKit.Outcome
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #475: a transcript the user deleted is never transcribed again by an automatic path (the nightly sweep's pick, the
 * queue drain, an after-call run); only the user's own Transcribe or Transcribe again clears the lasting mark. The mark
 * outlives the 7-day stamp prune, and a rename and a merge carry it. Real Room, real queue pick, real runner pre-check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserDeletedTextTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val db get() = TranscriptDatabase.get(context)
    private val marks get() = db.textDeleteDao()
    private val names = listOf("a.ogg", "b.ogg", "new.ogg", "merged.ogg")

    @Before
    fun setUp() {
        FakeNativeAbort.install()
        QueueTestKit.reset(context, rows = names, catalogued = names)
        QueueTestKit.startWorkManager(workManagerRule, script)
        TextDeleteTestKit.reset(context)
        DeleteStamps.reader = DeleteStamps.RoomReader
        LibraryTextDeleter.enqueueWorker = { _, _ -> }
        LibraryTextDeleter.cancels = LibraryTextDeleter.Cancels({ _, _ -> }, { _, _ -> })
        script.next = { Outcome.SUCCESS }
    }

    @After
    fun tearDown() {
        QueueTestKit.reset(context, rows = names, catalogued = names)
        TextDeleteTestKit.reset(context)
        EngineRuns.clearForTest()
    }

    private suspend fun recordingWithTranscript(name: String) {
        RecordingCatalog.recordLocal(context, name, "content://local/$name".toUri(), 10L, 100L, origin = RecordingOrigin.RECORDED)
        db.transcriptDao().upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, "m", "he", 1L, null))
        db.transcriptDao().replaceSegments(name, listOf(TranscriptSegmentEntry(displayName = name, startMs = 0, endMs = 1, text = "secret words")))
    }

    private suspend fun runAs(kind: RunKind, name: String) =
        TranscriptionRunner(context, audioDurationMs = { 60_000L }, onFinished = { _, _ -> }) { _, _, _, _, _, _, _ ->
            listOf(TranscriptSegment(0, 1000, "secret words"))
        }.runBatch("small-q5_1", "/models/small.bin", "he", listOf(name),
            request = RunRequest(kind, requestSeq = DeleteStamps.requestSeqNow(context).seq))

    private suspend fun delete(name: String) =
        LibraryTextDeleter.deleteNow(context, listOf(name), LibraryRowActions.Page.Transcripts, seq = 1L)

    @Test
    fun `after a delete the sweep does not pick it, and no automatic run transcribes it`() = runBlocking {
        recordingWithTranscript("a.ogg")
        delete("a.ogg")

        assertFalse("the sweep's pick offered a deleted transcript", "a.ogg" in TranscriptionQueue.pending(context))
        runAs(RunKind.SWEEP, "a.ogg")
        runAs(RunKind.AFTER_CALL, "a.ogg")
        assertNull("the deleted words came back", db.transcriptDao().findTranscript("a.ogg"))
    }

    @Test
    fun `the user's tap clears the mark and transcribes it`() = runBlocking {
        recordingWithTranscript("a.ogg")
        delete("a.ogg")

        TranscriptRepository.retry(context, "a.ogg")

        assertNull(marks.userDeleted("a.ogg"))
        runAs(RunKind.TAP, "a.ogg")
        assertEquals(TranscriptState.DONE, db.transcriptDao().findTranscript("a.ogg")?.state)
    }

    @Test
    fun `the mark survives 8 days, after the stamps were pruned`() = runBlocking {
        val now = 10_000_000_000L
        LibraryTextDeleter.clock = { now }
        recordingWithTranscript("a.ogg")
        delete("a.ogg")

        LibraryTextDeleter.clock = { now + TimeUnit.DAYS.toMillis(8) }
        LibraryTextDeleter.atAppStart(context)

        assertNull("the stamps were pruned", marks.maxId())
        assertNotNull(marks.userDeleted("a.ogg"))
        assertFalse("a.ogg" in TranscriptionQueue.pending(context))
        runAs(RunKind.SWEEP, "a.ogg")
        assertNull(db.transcriptDao().findTranscript("a.ogg"))
    }

    @Test
    fun `a rename carries the mark`() = runBlocking {
        recordingWithTranscript("a.ogg")
        delete("a.ogg")

        assertTrue(TranscriptRekey.rename(context, "a.ogg", "new.ogg"))

        assertNull(marks.userDeleted("a.ogg"))
        assertNotNull(marks.userDeleted("new.ogg"))
    }

    @Test
    fun `a merge carries the mark when any part has it, the later time wins`() = runBlocking {
        LibraryTextDeleter.clock = { 500L }
        recordingWithTranscript("a.ogg")
        delete("a.ogg")
        recordingWithTranscript("b.ogg")

        MergeMetadata.onMerge(context, "merged.ogg", listOf(
            MergePartEntry("merged.ogg", 1, "a.ogg", 0, 236, 0L, 5_000_000L, 1L, 21_333L, 0L),
            MergePartEntry("merged.ogg", 2, "b.ogg", 236, 142, 5_000_000L, 3_000_000L, 2L, 21_333L, 0L),
        ))

        assertEquals(500L, marks.userDeleted("merged.ogg")?.deletedAt)
    }

    @Test
    fun `review r2 M1 - a merge with one deleted part is DONE and keeps the kept words through the start and Stop clean-up`() = runBlocking {
        recordingWithTranscript("a.ogg")
        delete("a.ogg")
        recordingWithTranscript("b.ogg")

        MergeMetadata.onMerge(context, "merged.ogg", listOf(
            MergePartEntry("merged.ogg", 1, "a.ogg", 0, 236, 0L, 5_000_000L, 1L, 21_333L, 0L),
            MergePartEntry("merged.ogg", 2, "b.ogg", 236, 142, 5_000_000L, 3_000_000L, 2L, 21_333L, 0L),
        ))
        assertEquals("the hole is the user's own deletion, not missing work", TranscriptState.DONE, db.transcriptDao().findTranscript("merged.ogg")?.state)

        TranscriptionQueue.releaseStaleWork(context) // the app-start clean-up
        TranscriptionScheduler.stopNow(context)       // the pill's Stop clean-up

        assertEquals("the kept part's words were deleted", listOf("secret words"), db.transcriptDao().segmentsFor("merged.ogg").map { it.text })
        assertNotNull(marks.userDeleted("merged.ogg"))
    }

    @Test
    fun `a merge where an unfinished part was NOT deleted by the user stays QUEUED for the missing stretch`() = runBlocking {
        recordingWithTranscript("b.ogg")
        RecordingCatalog.recordLocal(context, "a.ogg", "content://local/a.ogg".toUri(), 10L, 100L, origin = RecordingOrigin.RECORDED) // never transcribed

        MergeMetadata.onMerge(context, "merged.ogg", listOf(
            MergePartEntry("merged.ogg", 1, "a.ogg", 0, 236, 0L, 5_000_000L, 1L, 21_333L, 0L),
            MergePartEntry("merged.ogg", 2, "b.ogg", 236, 142, 5_000_000L, 3_000_000L, 2L, 21_333L, 0L),
        ))

        assertEquals(TranscriptState.QUEUED, db.transcriptDao().findTranscript("merged.ogg")?.state)
    }

    @Test
    fun `review r2 L2 - a full delete of the recording clears its lasting mark`() = runBlocking {
        recordingWithTranscript("a.ogg")
        delete("a.ogg")

        com.baba.callvault.data.transcripts.TranscriptCascade.deleteFor(context, listOf("a.ogg"), com.baba.callvault.data.transcripts.CascadeReason.USER_DELETE)

        assertNull(marks.userDeleted("a.ogg"))
    }

    @Test
    fun `a Summaries delete sets no lasting mark`() = runBlocking {
        recordingWithTranscript("a.ogg")
        LibraryTextDeleter.deleteNow(context, listOf("a.ogg"), LibraryRowActions.Page.Summaries, seq = 1L)

        assertNull(marks.userDeleted("a.ogg"))
    }
}
