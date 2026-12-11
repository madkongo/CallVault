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
import androidx.work.Data
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.LibraryTextDeleter
import com.baba.callvault.data.transcripts.TextDeleteTestKit
import com.baba.callvault.data.transcripts.TranscribeAgain
import com.baba.callvault.data.transcripts.TranscriptRepository
import com.baba.callvault.data.transcripts.db.TextKind
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.transcription.QueueTestKit.Outcome
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G11-A2 §8 `RequestSeqTest` (R3-M1): "a run requested before a delete and claimed after it stores nothing." Through the real
 * request sites (a tap's retry, Transcribe again, the queue drain), the real WorkManager request (its inputs as the worker reads
 * them), the real Room stamps written by [LibraryTextDeleter], and the real runner's pre-check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RequestSeqTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val db get() = TranscriptDatabase.get(context)
    private val names = listOf("a.ogg", "b.ogg", "other.ogg")

    @Before
    fun setUp() {
        FakeNativeAbort.install()
        QueueTestKit.reset(context, rows = names, catalogued = names)
        QueueTestKit.startWorkManager(workManagerRule, script)
        // Its own database (review r2 L1): a delete on a phone with no transcripts.db deletes nothing and stamps nothing, so this
        // class must never depend on an earlier class having created it.
        TranscriptDatabase.get(context)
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
        context.getSharedPreferences("cv_transcribe_again", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private suspend fun catalogued(name: String) = RecordingCatalog.recordLocal(context, name, "content://local/$name".toUri(), 10L, 100L, origin = RecordingOrigin.RECORDED)

    /** The request the worker would build from the enqueued run's inputs (TranscriptionWorker's own reading). */
    private fun requestOf(input: Data) = RunRequest(
        RunKind.TAP,
        requestSeq = input.getLong(TranscriptionWorker.KEY_REQUEST_SEQ, 0L),
        requestSeqUnread = input.getBoolean(TranscriptionWorker.KEY_REQUEST_SEQ_UNREAD, false),
    )

    private suspend fun run(name: String, request: RunRequest) =
        TranscriptionRunner(context, audioDurationMs = { 60_000L }, onFinished = { _, _ -> }) { _, _, _, _, _, _, _ ->
            listOf(TranscriptSegment(0, 1000, "שלום עולם"))
        }.runBatch("small-q5_1", "/models/small.bin", "he", listOf(name), request = request)

    @Test
    fun `a tap reads the sequence when requested - a delete before it does not block, a delete after it stores nothing`() = runBlocking {
        catalogued("a.ogg"); catalogued("b.ogg")
        listOf("a.ogg", "b.ogg").forEach { db.transcriptDao().upsertTranscript(TranscriptEntry(it, TranscriptState.DONE, "m", "he", 5L, null)) }
        // "a" was transcribed and its text deleted yesterday; the user now taps Transcribe on it again.
        LibraryTextDeleter.deleteNow(context, listOf("a.ogg"), LibraryRowActions.Page.Transcripts, seq = 1L)
        val stampBefore = db.textDeleteDao().maxId()!!

        TranscriptRepository.retry(context, "a.ogg")
        val tapA = requestOf(script.runs.last().second)
        assertEquals("the sequence read at the request", stampBefore, tapA.requestSeq)
        run("a.ogg", tapA)
        assertEquals("a delete made BEFORE the request blocked it", TranscriptState.DONE, db.transcriptDao().findTranscript("a.ogg")?.state)

        // Requested now, claimed after a delete (the run waits on the permit while the user deletes the text).
        TranscriptRepository.retry(context, "b.ogg")
        val tapB = requestOf(script.runs.last().second)
        LibraryTextDeleter.deleteNow(context, listOf("b.ogg"), LibraryRowActions.Page.Transcripts, seq = 2L)
        run("b.ogg", tapB)
        assertNull("deleted text came back", db.transcriptDao().observe("b.ogg").first())
    }

    @Test
    fun `review r1 LOW - a tap made while a delete is still committing waits for it and is not blocked by its stamp`() = runBlocking {
        catalogued("a.ogg")
        db.transcriptDao().upsertTranscript(TranscriptEntry("a.ogg", TranscriptState.DONE, "m", "he", 5L, null))
        val release = java.util.concurrent.CountDownLatch(1)
        LibraryTextDeleter.cancels = LibraryTextDeleter.Cancels({ _, _ -> release.await(30, java.util.concurrent.TimeUnit.SECONDS) }, { _, _ -> })
        LibraryTextDeleter.delete(context, listOf("a.ogg"), LibraryRowActions.Page.Transcripts) // the delete tap: still committing

        val tap = async(kotlinx.coroutines.Dispatchers.IO) { TranscriptRepository.retry(context, "a.ogg") } // the Transcribe tap after it
        kotlinx.coroutines.delay(200)
        release.countDown()
        tap.await()

        val request = requestOf(script.runs.last().second)
        assertTrue("the tap read a sequence below the delete's stamp", request.requestSeq!! >= db.textDeleteDao().newestId("a.ogg", TextKind.TRANSCRIPT)!!)
        run("a.ogg", request)
        assertEquals(TranscriptState.DONE, db.transcriptDao().findTranscript("a.ogg")?.state)
        assertNull("the tap cleared the user-deleted mark", db.textDeleteDao().userDeleted("a.ogg"))
    }

    @Test
    fun `review r1 LOW - a tap whose caller is cancelled after the row reset still enqueues its run`() = runBlocking {
        catalogued("a.ogg")
        val release = java.util.concurrent.CountDownLatch(1)
        LibraryTextDeleter.cancels = LibraryTextDeleter.Cancels({ _, _ -> release.await(30, java.util.concurrent.TimeUnit.SECONDS) }, { _, _ -> })
        LibraryTextDeleter.delete(context, listOf("other.ogg"), LibraryRowActions.Page.Transcripts)
        val before = script.runs.size

        val tap = launch(kotlinx.coroutines.Dispatchers.IO) { TranscriptRepository.retry(context, "a.ogg") }
        kotlinx.coroutines.delay(200)
        tap.cancel() // a rotation cancels the screen's scope while the tap waits
        release.countDown()
        tap.join()
        withTimeout(10_000) { while (script.runs.size == before) kotlinx.coroutines.delay(20) }

        assertEquals("a.ogg", script.runs.last().second.getString(TranscriptionWorker.KEY_DISPLAY_NAME))
    }

    @Test
    fun `Transcribe again reads the sequence when requested`() = runBlocking {
        catalogued("a.ogg")
        db.transcriptDao().upsertTranscript(TranscriptEntry("a.ogg", TranscriptState.DONE, "m", "he", 5L, null))
        db.transcriptDao().replaceSegments("a.ogg", listOf(TranscriptSegmentEntry(displayName = "a.ogg", startMs = 0, endMs = 1, text = "old")))
        val stamp = db.textDeleteDao().stamp("other.ogg", TextKind.TRANSCRIPT, 1L)

        TranscribeAgain.start(context, "a.ogg", language = null, service = null, deleteSummary = false)

        val tags = TranscriptionTags.parse(QueueTestKit.tapInfos(context, "a.ogg").single().tags)
        assertEquals(stamp, tags.requestSeq)
        assertEquals(stamp, script.runs.last().second.getLong(TranscriptionWorker.KEY_REQUEST_SEQ, -1L))
    }

    @Test
    fun `an unreadable read is the explicit UNREAD flag on a tap (input and tag), never 0`() = runBlocking {
        catalogued("a.ogg")
        DeleteStamps.reader = object : DeleteStamps.Reader {
            override suspend fun newestId(context: Context, name: String, kind: DeleteStamps.Kind): Long? = error("unreadable")
            override suspend fun maxId(context: Context): Long? = error("unreadable")
        }

        TranscriptRepository.retry(context, "a.ogg")

        val input = script.runs.last().second
        assertTrue(input.getBoolean(TranscriptionWorker.KEY_REQUEST_SEQ_UNREAD, false))
        val tags = TranscriptionTags.parse(QueueTestKit.tapInfos(context, "a.ogg").single().tags)
        assertTrue(tags.requestSeqUnread)
        assertNull("an UNREAD request carries no number", tags.requestSeq)
    }

    @Test
    fun `the queue drain carries the sequence it was requested with, and an unreadable read leaves it to read per recording`() = runBlocking {
        val stamp = db.textDeleteDao().stamp("other.ogg", TextKind.TRANSCRIPT, 1L)

        TranscriptionScheduler.requestNow(context)
        assertEquals(stamp, script.runs.last().second.keyValueMap[TranscriptionWorker.KEY_REQUEST_SEQ])

        DeleteStamps.reader = object : DeleteStamps.Reader {
            override suspend fun newestId(context: Context, name: String, kind: DeleteStamps.Kind): Long? = error("unreadable")
            override suspend fun maxId(context: Context): Long? = error("unreadable")
        }
        TranscriptionScheduler.requestNow(context)
        val drain = script.runs.last().second
        assertFalse(drain.keyValueMap.containsKey(TranscriptionWorker.KEY_REQUEST_SEQ))
        assertFalse(drain.getBoolean(TranscriptionWorker.KEY_REQUEST_SEQ_UNREAD, false))
    }
}
