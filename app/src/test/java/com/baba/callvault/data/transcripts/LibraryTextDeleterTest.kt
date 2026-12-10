/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.UserWrites
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.db.TextKind
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.system.interop.FakeSidecarFiles
import com.baba.callvault.system.interop.TextSidecarRefresh
import com.baba.callvault.system.interop.TextSidecarRefreshWorker
import com.baba.callvault.system.interop.TranscriptSidecar
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * G11-A2 §8 `LibraryTextDeleterTest` (H3, M9, L4, L11, R2-H1, R2-M4, L10): Room (the app's database) plus fake folders, fake
 * cancels and a fake enqueue. The worker is the real [TextSidecarRefreshWorker], run with [TestListenableWorkerBuilder].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LibraryTextDeleterTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = TranscriptDatabase.get(context)
    private val marks get() = db.textDeleteDao()
    private val rec: Uri = "content://tree/rec".toUri()
    private val drive: Uri = "content://tree/drive".toUri()
    private val files = FakeSidecarFiles()
    private val originalFiles = TranscriptSidecar.files
    private val originalWriter = UserWrites.noteRowWriter
    private val originalSidecar = UserWrites.sidecarRefresher
    private val originalReads = UserWrites.reads

    private val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val enqueued: MutableList<ExistingWorkPolicy> = Collections.synchronizedList(ArrayList())

    @Before
    fun setUp() = runBlocking<Unit> {
        wipeRows()
        TextDeleteTestKit.reset(context)
        LibraryTextDeleter.cancels = LibraryTextDeleter.Cancels(
            transcription = { _, names -> calls += "cancel-transcription:${names.sorted()}" },
            summary = { _, names -> calls += "cancel-summary:${names.sorted()}" },
        )
        LibraryTextDeleter.enqueueWorker = { _, policy -> enqueued += policy; calls += "enqueue-worker" }
        TranscriptSidecar.files = files
        val prefs = AppPreferences(context)
        prefs.setRecordingFolderUri(rec)
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setWriteTranscriptSidecarEnabled(true)
        context.getSharedPreferences("cv_transcribe_again", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() = runBlocking<Unit> {
        wipeRows()
        TextDeleteTestKit.reset(context)
        TranscriptSidecar.files = originalFiles
        UserWrites.noteRowWriter = originalWriter
        UserWrites.sidecarRefresher = originalSidecar
        UserWrites.reads = originalReads
        val prefs = AppPreferences(context)
        prefs.setRecordingFolderUri(null)
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setWriteTranscriptSidecarEnabled(false)
        context.getSharedPreferences("cv_transcribe_again", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private suspend fun wipeRows() {
        db.transcriptDao().allTranscripts().forEach { db.transcriptDao().deleteFor(it.displayName) }
        listOf("a.ogg", "b.ogg", "c.ogg").forEach { db.summaryDao().deleteFor(it) }
    }

    private suspend fun transcript(name: String, words: String = "hello there") {
        db.transcriptDao().upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, "m", "en", 1L, null))
        db.transcriptDao().replaceSegments(name, listOf(TranscriptSegmentEntry(displayName = name, startMs = 0L, endMs = 1000L, text = words)))
    }

    private suspend fun summary(name: String, intent: String = "Chasing invoice 4021") = db.summaryDao().upsert(
        CallSummaryEntry(
            displayName = name,
            document = """{"intent":"$intent","summary":"Something was said.","keyPoints":[],"decisions":[],"actionItems":[],"keyFacts":[]}""",
            searchText = intent, model = "m", createdAt = 1L,
        ),
    )

    private suspend fun deleteAndWait(names: List<String>, page: LibraryRowActions.Page): LibraryTextDeleter.BatchResult {
        val seq = LibraryTextDeleter.delete(context, names, page)
        return withTimeout(10_000) { LibraryTextDeleter.results.first { queued -> queued.any { it.seq == seq } } }.first { it.seq == seq }
    }

    /** The device pass (no network). */
    private suspend fun runWorker(input: androidx.work.Data = androidx.work.Data.EMPTY): ListenableWorker.Result =
        TestListenableWorkerBuilder<TextSidecarRefreshWorker>(context).setInputData(input).build().doWork()

    /** The Drive pass (CONNECTED), queued only while Drive is in use. */
    private suspend fun runDriveWorker(): ListenableWorker.Result =
        TestListenableWorkerBuilder<com.baba.callvault.system.interop.TextSidecarDriveRefreshWorker>(context).build().doWork()

    // --- the transaction ---

    @Test
    fun `a Transcripts delete removes the words, stamps TRANSCRIPT and SUMMARY, and marks the sidecar, in one commit`() = runBlocking {
        transcript("a.ogg"); summary("a.ogg")

        val result = deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)

        assertEquals(listOf("a.ogg"), result.deleted)
        assertTrue(result.failed.isEmpty())
        assertEquals(1, result.sidecarsPending)
        assertNull(db.transcriptDao().findTranscript("a.ogg"))
        assertNotNull("a stored summary is not deleted by a transcript delete (L6)", db.summaryDao().summary("a.ogg"))
        assertNotNull(marks.newestId("a.ogg", TextKind.TRANSCRIPT))
        assertNotNull("a summary requested from the deleted words must store nothing (L6)", marks.newestId("a.ogg", TextKind.SUMMARY))
        assertNotNull(marks.dirty("a.ogg"))
        assertEquals(listOf(ExistingWorkPolicy.APPEND_OR_REPLACE), enqueued.toList())
    }

    @Test
    fun `all-or-nothing - a throwing transaction leaves no row deleted, no stamp and no mark, and the name stays selected`() = runBlocking {
        transcript("a.ogg"); transcript("b.ogg")
        LibraryTextDeleter.insideTransactionForTest = { name -> if (name == "b.ogg") throw android.database.sqlite.SQLiteFullException("full") }

        val result = deleteAndWait(listOf("a.ogg", "b.ogg"), LibraryRowActions.Page.Transcripts)

        assertEquals(listOf("a.ogg"), result.deleted)
        assertEquals(listOf("b.ogg"), result.failed)
        assertNotNull("rolled back: the words are still there", db.transcriptDao().findTranscript("b.ogg"))
        assertNull("rolled back: no stamp", marks.newestId("b.ogg", TextKind.TRANSCRIPT))
        assertNull("rolled back: no mark", marks.dirty("b.ogg"))
        assertNull(db.transcriptDao().findTranscript("a.ogg"))
        assertNotNull(marks.dirty("a.ogg"))
    }

    @Test
    fun `R2-H1 - a Summaries delete issues no transcription cancel, writes only a SUMMARY stamp, and keeps the backup and the transcript`() = runBlocking {
        transcript("a.ogg"); summary("a.ogg")
        TranscribeAgainBackup.save(context, db.transcriptDao().findTranscript("a.ogg")!!)

        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Summaries)

        assertEquals(listOf("cancel-summary:[a.ogg]", "enqueue-worker"), calls.toList())
        assertNull(db.summaryDao().summary("a.ogg"))
        assertNotNull(db.transcriptDao().findTranscript("a.ogg"))
        assertNotNull(TranscribeAgainBackup.peek(context, "a.ogg"))
        assertNull(marks.newestId("a.ogg", TextKind.TRANSCRIPT))
        assertNotNull(marks.newestId("a.ogg", TextKind.SUMMARY))
        assertNotNull(marks.dirty("a.ogg"))
    }

    @Test
    fun `a Transcripts delete cancels both, then clears the backup after the commit, then queues the worker`() = runBlocking {
        transcript("a.ogg")
        TranscribeAgainBackup.save(context, db.transcriptDao().findTranscript("a.ogg")!!)

        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)

        assertEquals(listOf("cancel-transcription:[a.ogg]", "cancel-summary:[a.ogg]", "enqueue-worker"), calls.toList())
        assertNull(TranscribeAgainBackup.peek(context, "a.ogg"))
    }

    @Test
    fun `L10 - the cancels are issued before the FIFO item, and a blocking cancel does not delay a note save`() = runBlocking {
        transcript("a.ogg")
        val release = CountDownLatch(1)
        val noteSaved = CountDownLatch(1)
        val order: MutableList<String> = Collections.synchronizedList(ArrayList())
        LibraryTextDeleter.cancels = LibraryTextDeleter.Cancels(
            transcription = { _, _ -> order += "cancel"; release.await(30, TimeUnit.SECONDS) },
            summary = { _, _ -> },
        )
        LibraryTextDeleter.insideTransactionForTest = { order += "delete" }
        UserWrites.reads = UserWrites.Reads({ _, _ -> true }, { _, _ -> true }, { null })
        UserWrites.sidecarRefresher = { _, _ -> }
        UserWrites.noteRowWriter = { _, _, _ -> order += "note"; noteSaved.countDown() }

        val seq = LibraryTextDeleter.delete(context, listOf("a.ogg"), LibraryRowActions.Page.Transcripts)
        UserWrites.note(context, "other.ogg", "typed while the cancel blocks")

        assertTrue("the note save waited for a blocking cancel", noteSaved.await(10, TimeUnit.SECONDS))
        assertFalse("the delete ran before its cancels", "delete" in order)
        release.countDown()
        withTimeout(10_000) { LibraryTextDeleter.results.first { queued -> queued.any { it.seq == seq } } }
        assertEquals(listOf("cancel", "note", "delete"), order.toList())
    }

    // --- the result (L4) ---

    @Test
    fun `results are queued - two deletes finishing before the page looks are both kept, in order, until each is seen`() = runBlocking {
        transcript("a.ogg"); transcript("b.ogg")
        val first = deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)
        val second = deleteAndWait(listOf("b.ogg"), LibraryRowActions.Page.Transcripts)

        assertEquals(listOf(first.seq, second.seq), LibraryTextDeleter.results.value.map { it.seq })
        LibraryTextDeleter.markSeen(first.seq)
        assertEquals(listOf(second.seq), LibraryTextDeleter.results.value.map { it.seq })
        LibraryTextDeleter.markSeen(first.seq) // seen twice: nothing else leaves
        assertEquals(listOf(second.seq), LibraryTextDeleter.results.value.map { it.seq })
    }

    // --- the worker ---

    @Test
    fun `after the commit the worker clears a file that holds only deleted text, on the device and in Drive`() = runBlocking {
        useDrive()
        transcript("a.ogg")
        files.put(rec, "a.md", "hello there")
        files.put(drive, "a.md", "hello there")
        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)

        assertEquals(ListenableWorker.Result.success(), runDriveWorker())

        assertNull(files.textOf(rec, "a.md"))
        assertNull(files.textOf(drive, "a.md"))
        assertNull(marks.dirty("a.ogg"))
    }

    @Test
    fun `#539 T1 - a TRASH delete clears the md like any delete, and a restore writes the words back into it`() = runBlocking {
        val settings = LibraryTextDeleter.trashSettings
        val enqueue = com.baba.callvault.data.trash.TextTrash.enqueueWorker
        LibraryTextDeleter.trashSettings = { fixedKeep(30) }
        com.baba.callvault.data.trash.TextTrash.enqueueWorker = { calls += "restore-enqueue" }
        try {
            transcript("a.ogg")
            files.put(rec, "a.md", "hello there")
            val seq = LibraryTextDeleter.delete(context, listOf("a.ogg"), LibraryRowActions.Page.Transcripts, com.baba.callvault.data.trash.DeleteChoice.TRASH)
            val result = withTimeout(10_000) { LibraryTextDeleter.results.first { q -> q.any { it.seq == seq } } }.first { it.seq == seq }
            assertEquals(listOf("a.ogg"), result.deleted)
            assertEquals(ListenableWorker.Result.success(), runWorker())
            assertNull("the trashed words left the .md", files.textOf(rec, "a.md"))

            val key = db.trashDao().entriesOf("a.ogg", com.baba.callvault.data.transcripts.db.TrashKind.TRANSCRIPT).single().let {
                com.baba.callvault.data.trash.TrashKey(it.displayName, it.kind, it.trashedAt)
            }
            assertEquals(com.baba.callvault.data.trash.RestoreResult.Restored(), com.baba.callvault.data.trash.TextTrash.restore(context, key))
            assertTrue(calls.contains("restore-enqueue"))
            assertEquals(ListenableWorker.Result.success(), runWorker())

            assertTrue("the .md has the words again", files.textOf(rec, "a.md").orEmpty().contains("hello there"))
            assertNull(marks.dirty("a.ogg"))
        } finally {
            LibraryTextDeleter.trashSettings = settings
            com.baba.callvault.data.trash.TextTrash.enqueueWorker = enqueue
        }
    }

    private fun fixedKeep(days: Int) = object : com.baba.callvault.data.trash.TrashSettings {
        override fun keepDays(): Int = days
        override fun setKeepDays(days: Int) = Unit
        override fun deleteDefault() = com.baba.callvault.data.trash.DeleteDefault.ASK
        override fun setDeleteDefault(value: com.baba.callvault.data.trash.DeleteDefault) = Unit
    }

    @Test
    fun `after a summary delete the worker rewrites the file with the transcript only (WROTE)`() = runBlocking {
        transcript("a.ogg"); summary("a.ogg")
        files.put(rec, "a.md", "hello there\nChasing invoice 4021")
        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Summaries)

        assertEquals(ListenableWorker.Result.success(), runWorker())

        val text = files.textOf(rec, "a.md").orEmpty()
        assertTrue(text.contains("hello there"))
        assertFalse(text.contains("Chasing invoice 4021"))
        assertNull(marks.dirty("a.ogg"))
    }

    @Test
    fun `R2-M4 - setting off, an old md present - the mark is written and the file loses the deleted text, none is created`() = runBlocking {
        AppPreferences(context).setWriteTranscriptSidecarEnabled(false)
        useDrive()
        transcript("a.ogg"); summary("a.ogg")
        transcript("b.ogg")
        files.put(rec, "a.md", "hello there\nChasing invoice 4021")
        files.put(drive, "a.md", "hello there\nChasing invoice 4021")
        files.put(rec, "b.md", "hello there")
        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Summaries)
        deleteAndWait(listOf("b.ogg"), LibraryRowActions.Page.Transcripts)
        assertNotNull("the mark is written whatever the setting", marks.dirty("a.ogg"))
        files.creates = 0

        assertEquals(ListenableWorker.Result.success(), runDriveWorker())

        assertFalse("REWROTE: the device file lost the summary", files.textOf(rec, "a.md")!!.contains("Chasing invoice 4021"))
        assertFalse("REWROTE in place on Drive (R3-M3)", files.textOf(drive, "a.md")!!.contains("Chasing invoice 4021"))
        assertNull("CLEARED: nothing left, the file is deleted", files.textOf(rec, "b.md"))
        assertEquals("never created with the setting off", 0, files.creates)
        assertEquals(0, marks.dirtyCount())
    }

    @Test
    fun `R2-M4 - setting off and no md, from a positive listing - NOTHING, the mark is cleared and no file is created`() = runBlocking {
        AppPreferences(context).setWriteTranscriptSidecarEnabled(false)
        transcript("a.ogg"); summary("a.ogg")
        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Summaries)

        assertEquals(ListenableWorker.Result.success(), runWorker())

        assertEquals(0, files.creates)
        assertNull(marks.dirty("a.ogg"))
    }

    @Test
    fun `FAILED keeps the mark and retries with no cap, and a listing that fails is never no file`() = runBlocking {
        transcript("a.ogg")
        files.put(rec, "a.md", "hello there")
        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)
        files.refuseDelete = true

        repeat(12) { assertEquals("run $it gave up", ListenableWorker.Result.retry(), runWorker()) }
        assertEquals(12, marks.dirty("a.ogg")!!.attempts)
        assertEquals("hello there", files.textOf(rec, "a.md"))

        files.refuseDelete = false
        files.unlistable += rec
        assertEquals(ListenableWorker.Result.retry(), runWorker())
        assertNotNull("an unlistable folder is not 'no file'", marks.dirty("a.ogg"))

        files.unlistable.clear()
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertNull(files.textOf(rec, "a.md"))
        assertNull(marks.dirty("a.ogg"))
    }

    @Test
    fun `Drive offline - the mark is kept and retried`() = runBlocking {
        useDrive()
        transcript("a.ogg")
        files.put(drive, "a.md", "hello there")
        files.unlistable += drive
        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)

        assertEquals(ListenableWorker.Result.retry(), runDriveWorker())

        assertEquals("hello there", files.textOf(drive, "a.md"))
        assertNotNull(marks.dirty("a.ogg"))
    }

    @Test
    fun `review r1 MED - Drive in use and offline, the device md is cleaned at once by the pass that needs no network`() = runBlocking {
        useDrive()
        transcript("a.ogg")
        files.put(rec, "a.md", "hello there")
        files.put(drive, "a.md", "hello there")
        files.unlistable += drive
        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)

        assertEquals("the device pass waited for Drive", ListenableWorker.Result.success(), runWorker())

        assertNull("the device md still holds the deleted text", files.textOf(rec, "a.md"))
        assertEquals("hello there", files.textOf(drive, "a.md"))
        assertNotNull("the Drive pass still owns the mark", marks.dirty("a.ogg"))

        files.unlistable.clear()
        assertEquals(ListenableWorker.Result.success(), runDriveWorker())
        assertNull(files.textOf(drive, "a.md"))
        assertNull(marks.dirty("a.ogg"))
    }

    @Test
    fun `the worker takes no names from its input - it reads sidecar_dirty`() = runBlocking {
        transcript("a.ogg"); transcript("b.ogg")
        files.put(rec, "a.md", "hello there")
        files.put(rec, "b.md", "hello there")
        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)

        assertEquals(ListenableWorker.Result.success(), runWorker(workDataOf("displayName" to "b.ogg", "names" to arrayOf("b.ogg"))))

        assertNull("the marked name was cleaned", files.textOf(rec, "a.md"))
        assertEquals("a name in the input was not acted on", "hello there", files.textOf(rec, "b.md"))
    }

    @Test
    fun `one device listing per run, not one per recording`() = runBlocking {
        listOf("a.ogg", "b.ogg", "c.ogg").forEach { transcript(it); files.put(rec, it.removeSuffix(".ogg") + ".md", "hello there") }
        deleteAndWait(listOf("a.ogg", "b.ogg", "c.ogg"), LibraryRowActions.Page.Transcripts)
        files.listings = 0

        assertEquals(ListenableWorker.Result.success(), runWorker())

        assertEquals(1, files.listings)
    }

    @Test
    fun `a mark made again while the worker runs is not cleared by that run`() = runBlocking {
        transcript("a.ogg")
        deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)
        val read = marks.dirty("a.ogg")!!
        marks.markDirty("a.ogg", read.since) // a second delete marks it again (the same clock reading still rises)

        assertEquals(0, marks.clearDirtyIf("a.ogg", read.since))
        assertNotNull(marks.dirty("a.ogg"))
    }

    // --- start and the notice ---

    @Test
    fun `app start queues the worker when marks exist (a death between the commit and the enqueue), and prunes old stamps`() = runBlocking {
        LibraryTextDeleter.clock = { 10_000_000_000L }
        marks.markDirty("a.ogg", 1L)
        marks.stamp("old.ogg", TextKind.TRANSCRIPT, now = 1L)
        val young = marks.stamp("young.ogg", TextKind.TRANSCRIPT, now = 10_000_000_000L - 1_000L)

        LibraryTextDeleter.atAppStart(context)

        assertEquals(listOf(ExistingWorkPolicy.KEEP), enqueued.toList())
        assertNull("older than 7 days: pruned", marks.newestId("old.ogg", TextKind.TRANSCRIPT))
        assertEquals(young, marks.newestId("young.ogg", TextKind.TRANSCRIPT))

        TextDeleteTestKit.clearTables(context)
        enqueued.clear()
        LibraryTextDeleter.atAppStart(context)
        assertTrue("nothing owed: nothing queued", enqueued.isEmpty())
    }

    @Test
    fun `the notice counts marks older than 10 minutes`() = runBlocking {
        val now = 1_000_000_000L
        TextSidecarRefresh.clock = { now }
        marks.markDirty("fresh.ogg", now - TimeUnit.MINUTES.toMillis(9))
        assertEquals(0, TextSidecarRefresh.staleCount(context).first())

        marks.markDirty("old.ogg", now - TimeUnit.MINUTES.toMillis(11))
        marks.markDirty("older.ogg", now - TimeUnit.HOURS.toMillis(3))
        assertEquals(2, TextSidecarRefresh.staleCount(context).first())
    }

    @Test
    fun `with the setting off and no file positively known, the result does not claim files are updating, yet the mark is written`() = runBlocking {
        AppPreferences(context).setWriteTranscriptSidecarEnabled(false)
        transcript("a.ogg")
        context.getSharedPreferences("sidecar_marks", Context.MODE_PRIVATE).edit().clear().commit()
        com.baba.callvault.system.interop.SidecarMarks.markFound(context, listOf("other.md")) // settles nothing by itself
        val unknown = deleteAndWait(listOf("a.ogg"), LibraryRowActions.Page.Transcripts)
        assertEquals("UNKNOWN is never 'no file'", 1, unknown.sidecarsPending)

        transcript("b.ogg")
        files.put(rec, "x.md", "")
        assertTrue(com.baba.callvault.system.interop.SidecarMarks.settle(context))
        val none = deleteAndWait(listOf("b.ogg"), LibraryRowActions.Page.Transcripts)
        assertEquals(0, none.sidecarsPending)
        assertNotNull("the mark is written whatever the setting (R2-M4)", marks.dirty("b.ogg"))
    }

    @Test
    fun `the result wording is true - deleted, not deleted, and updating while files are pending`() {
        val r = LibraryTextDeleter.BatchResult(1L, LibraryRowActions.Page.Transcripts, listOf("a.ogg", "b.ogg"), listOf("c.ogg"), sidecarsPending = 2)
        val text = com.baba.callvault.ui.screens.textDeleteMessage(context, r)

        assertTrue(text, text.contains("Deleted 2 texts."))
        assertTrue(text, text.contains("1 couldn't be deleted"))
        assertTrue(text, text.contains("Updating the files beside the recordings"))
        val none = com.baba.callvault.ui.screens.textDeleteMessage(context, r.copy(sidecarsPending = 0))
        assertFalse(none.contains("Updating"))
    }

    private fun useDrive() {
        val prefs = AppPreferences(context)
        prefs.setDriveFolderUri(drive)
        prefs.setStorageTarget(StorageTarget.BOTH)
    }
}
