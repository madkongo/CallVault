/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.LibraryRowActions.Page
import com.baba.callvault.data.transcripts.LibraryTextDeleter
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.transcripts.db.TrashTextEntry
import com.baba.callvault.testing.IsolatedDbRule
import java.util.Collections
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
 * #539 part D (T1-T4, F14, F15): the text trash, on the app's transcripts.db opened through MIGRATION_15_16
 * ([MigratedTranscriptDb]), through the production deleter ([LibraryTextDeleter.deleteNow]) and the production cascade.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TextTrashTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: TranscriptDatabase
    private val trash get() = db.trashDao()
    private val marks get() = db.textDeleteDao()

    private val keep = FakeSettings(14)
    private val queued: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val originalSettings = LibraryTextDeleter.trashSettings
    private val originalDeleterEnqueue = LibraryTextDeleter.enqueueWorker
    private val originalTrashEnqueue = TextTrash.enqueueWorker
    private val originalClock = TextTrash.clock
    private val originalDeleterClock = LibraryTextDeleter.clock

    private class FakeSettings(var days: Int, var throws: Boolean = false) : TrashSettings {
        override fun keepDays(): Int = if (throws) throw IllegalStateException("prefs") else days
        override fun setKeepDays(days: Int) { this.days = days }
        override fun deleteDefault(): DeleteDefault = DeleteDefault.ASK
        override fun setDeleteDefault(value: DeleteDefault) = Unit
    }

    @Before
    fun setUp() {
        db = MigratedTranscriptDb.open(context)
        LibraryTextDeleter.trashSettings = { keep }
        LibraryTextDeleter.enqueueWorker = { _, _ -> queued += "deleter" }
        TextTrash.enqueueWorker = { queued += "restore" }
        TextTrash.clock = { NOW }
    }

    @After
    fun tearDown() {
        LibraryTextDeleter.trashSettings = originalSettings
        LibraryTextDeleter.enqueueWorker = originalDeleterEnqueue
        LibraryTextDeleter.insideTransactionForTest = null
        TextTrash.enqueueWorker = originalTrashEnqueue
        TextTrash.clock = originalClock
        LibraryTextDeleter.clock = originalDeleterClock
    }

    private suspend fun transcript(name: String, words: List<String> = listOf("שלום", "second line")) {
        db.transcriptDao().upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, "base-q5", null, 77L, null))
        db.transcriptDao().replaceSegments(
            name,
            words.mapIndexed { i, w -> TranscriptSegmentEntry(displayName = name, startMs = i * 1000L, endMs = i * 1000L + 900, text = w, speaker = if (i == 0) "you" else null) },
        )
    }

    private suspend fun summary(name: String, intent: String = "Chasing invoice 4021") = db.summaryDao().upsert(
        CallSummaryEntry(name, """{"intent":"$intent","summary":"x \"quoted\" \n line"}""", "m", 5L, intent),
    )

    private suspend fun delete(name: String, page: Page, choice: DeleteChoice = DeleteChoice.TRASH) =
        LibraryTextDeleter.deleteNow(context, listOf(name), page, 1L, choice)

    /** The newest entry of [name] and [kind] (the key now holds trashedAt too). */
    private suspend fun find(name: String, kind: TrashKind): TrashEntry? = trash.entriesOf(name, kind).firstOrNull()

    /** The newest payload of [name] and [kind], read from the table itself (so an orphan payload is seen too). */
    private fun text(name: String, kind: TrashKind): TrashTextEntry? =
        db.openHelper.readableDatabase.query(
            "SELECT payload, trashedAt FROM trash_text WHERE displayName = ? AND kind = ? ORDER BY trashedAt DESC LIMIT 1", arrayOf(name, kind.key),
        ).use { c -> if (c.moveToFirst()) TrashTextEntry(name, kind, c.getString(0), c.getLong(1)) else null }

    private suspend fun keyOf(name: String, kind: TrashKind): TrashKey = find(name, kind)?.key() ?: TrashKey(name, kind, 0L)
    private suspend fun tKey() = keyOf("a.ogg", TrashKind.TRANSCRIPT)
    private suspend fun sKey() = keyOf("a.ogg", TrashKind.SUMMARY)

    // --- T1 / T3 / T4: the delete writes the trash in the same transaction ---

    @Test
    fun `T1 - a TRASH transcript delete writes the payload and its entry, and the rows, stamps and marks go as before`() = runBlocking {
        transcript("a.ogg")

        val result = delete("a.ogg", Page.Transcripts)

        assertEquals(listOf("a.ogg"), result.deleted)
        assertNull(db.transcriptDao().findTranscript("a.ogg"))
        assertTrue(db.transcriptDao().segmentsFor("a.ogg").isEmpty())
        assertNotNull("the #475 mark is still written: nothing refills it while trashed", marks.userDeleted("a.ogg"))
        assertNotNull(marks.dirty("a.ogg"))
        val entry = find("a.ogg", TrashKind.TRANSCRIPT)!!
        assertEquals(TrashState.IN_TRASH, entry.state)
        assertFalse("text entries never hide a name", entry.hidesName)
        assertEquals(0L, entry.bytes)
        assertEquals("the keep setting read before the transaction", 14, entry.keepDays)
        assertEquals(LocalPlacement.NONE, entry.localPlacement)
        assertNull(entry.catalogJson)
        assertNotNull(text("a.ogg", TrashKind.TRANSCRIPT))
    }

    @Test
    fun `T1 - the app dying mid-transaction rolls back the payload, the entry and the delete together`() = runBlocking {
        transcript("a.ogg")
        LibraryTextDeleter.insideTransactionForTest = { throw android.database.sqlite.SQLiteFullException("killed") }

        val result = delete("a.ogg", Page.Transcripts)

        assertEquals(listOf("a.ogg"), result.failed)
        assertNotNull("rolled back: the words are still there", db.transcriptDao().findTranscript("a.ogg"))
        assertEquals(2, db.transcriptDao().segmentsFor("a.ogg").size)
        assertNull("rolled back: no entry", find("a.ogg", TrashKind.TRANSCRIPT))
        assertNull("rolled back: no payload", text("a.ogg", TrashKind.TRANSCRIPT))
        assertNull(marks.userDeleted("a.ogg"))
    }

    @Test
    fun `PERMANENT is the delete as before - no entry, no payload`() = runBlocking {
        transcript("a.ogg"); summary("a.ogg")

        delete("a.ogg", Page.Transcripts, DeleteChoice.PERMANENT)
        delete("a.ogg", Page.Summaries, DeleteChoice.PERMANENT)

        assertNull(db.transcriptDao().findTranscript("a.ogg"))
        assertNull(db.summaryDao().summary("a.ogg"))
        assertTrue(trash.all().isEmpty())
        assertNull(text("a.ogg", TrashKind.TRANSCRIPT))
    }

    @Test
    fun `trash turned Off before the commit - nothing is trashed, the delete is permanent`() = runBlocking {
        transcript("a.ogg")
        keep.days = TrashSettings.KEEP_OFF

        assertEquals(listOf("a.ogg"), delete("a.ogg", Page.Transcripts).deleted)

        assertNull(db.transcriptDao().findTranscript("a.ogg"))
        assertTrue(trash.all().isEmpty())
    }

    @Test
    fun `an unreadable keep setting keeps the text for the default days, never deletes it for good`() = runBlocking {
        transcript("a.ogg")
        keep.throws = true

        delete("a.ogg", Page.Transcripts)

        assertEquals(TrashSettings.DEFAULT_KEEP_DAYS, find("a.ogg", TrashKind.TRANSCRIPT)!!.keepDays)
    }

    @Test
    fun `nothing stored - no entry is written and the delete still succeeds`() = runBlocking {
        assertEquals(listOf("a.ogg"), delete("a.ogg", Page.Transcripts).deleted)
        assertEquals(listOf("a.ogg"), delete("a.ogg", Page.Summaries).deleted)
        assertTrue(trash.all().isEmpty())
    }

    @Test
    fun `a second trash of the same name and kind keeps both, even in the same millisecond`() = runBlocking {
        LibraryTextDeleter.clock = { 500L }
        transcript("a.ogg", listOf("first words"))
        delete("a.ogg", Page.Transcripts)
        transcript("a.ogg", listOf("second words"))
        delete("a.ogg", Page.Transcripts)

        val entries = trash.entriesFor("a.ogg").filter { it.kind == TrashKind.TRANSCRIPT }
        assertEquals("both trashed transcripts are kept", 2, entries.size)
        assertEquals(2, entries.map { it.trashedAt }.toSet().size)

        val (newer, older) = trash.entriesOf("a.ogg", TrashKind.TRANSCRIPT)
        assertEquals(RestoreResult.Restored(), TextTrash.restore(context, newer.key()))
        assertEquals(listOf("second words"), db.transcriptDao().segmentsFor("a.ogg").map { it.text })
        assertEquals("the older one while a newer transcript exists", RestoreResult.NewerText, TextTrash.restore(context, older.key()))
        assertNotNull(trash.text("a.ogg", TrashKind.TRANSCRIPT, older.trashedAt))
    }

    @Test
    fun `a trash next to an entry of another state never touches it`() = runBlocking {
        transcript("a.ogg")
        trash.put(textEntry("a.ogg", TrashKind.TRANSCRIPT).copy(state = TrashState.UNRECOGNISED, trashedAt = 7L))

        assertEquals(listOf("a.ogg"), delete("a.ogg", Page.Transcripts).deleted)

        assertEquals(TrashState.UNRECOGNISED, trash.find("a.ogg", TrashKind.TRANSCRIPT, 7L)!!.state)
        assertEquals(2, trash.entriesOf("a.ogg", TrashKind.TRANSCRIPT).size)
    }

    // --- rename (rekeyMarks) carries the trashed text (coordinator decision 3) ---

    @Test
    fun `a rename moves trashed text and its entries to the new name, and leaves a recording entry where it is`() = runBlocking {
        transcript("a.ogg"); summary("a.ogg")
        delete("a.ogg", Page.Transcripts)
        delete("a.ogg", Page.Summaries)
        trash.put(textEntry("a.ogg", TrashKind.RECORDING))

        db.withTransaction { marks.rekeyMarks("a.ogg", "b.ogg") }

        assertEquals(setOf(TrashKind.TRANSCRIPT, TrashKind.SUMMARY), trash.entriesFor("b.ogg").map { it.kind }.toSet())
        assertEquals(listOf(TrashKind.RECORDING), trash.entriesFor("a.ogg").map { it.kind })
        assertNull(text("a.ogg", TrashKind.TRANSCRIPT))
        assertNotNull(text("b.ogg", TrashKind.TRANSCRIPT))
        assertEquals(RestoreResult.Restored(), TextTrash.restore(context, keyOf("b.ogg", TrashKind.TRANSCRIPT)))
        assertEquals(2, db.transcriptDao().segmentsFor("b.ogg").size)
    }

    @Test
    fun `a rename onto a name whose trash holds the same key keeps both, payload with entry`() = runBlocking {
        LibraryTextDeleter.clock = { 900L }
        transcript("a.ogg", listOf("from a"))
        delete("a.ogg", Page.Transcripts)
        transcript("b.ogg", listOf("from b"))
        delete("b.ogg", Page.Transcripts)

        db.withTransaction { marks.rekeyMarks("a.ogg", "b.ogg") }

        val entries = trash.entriesOf("b.ogg", TrashKind.TRANSCRIPT)
        assertEquals(2, entries.size)
        val words = entries.map { e -> TextTrashPayload.decode(trash.text("b.ogg", TrashKind.TRANSCRIPT, e.trashedAt)!!.payload, "b.ogg") }
            .map { (it as TextTrashPayload.Text.Transcript).segments.single().text }.toSet()
        assertEquals(setOf("from a", "from b"), words)
    }

    // --- restore ---

    @Test
    fun `restore round trip - the transcript and its segments come back byte-identical and searchable, the mark cleared, the md re-dirtied`() = runBlocking {
        transcript("a.ogg")
        val before = db.transcriptDao().findTranscript("a.ogg")
        val segmentsBefore = db.transcriptDao().segmentsFor("a.ogg")
        delete("a.ogg", Page.Transcripts)
        marks.clearDirtyIf("a.ogg", marks.dirty("a.ogg")!!.since) // the worker ran: the .md lost the text
        queued.clear()

        assertEquals(RestoreResult.Restored(), TextTrash.restore(context, tKey()))

        assertEquals(before, db.transcriptDao().findTranscript("a.ogg"))
        assertEquals(segmentsBefore, db.transcriptDao().segmentsFor("a.ogg"))
        assertEquals(listOf("a.ogg"), db.transcriptDao().search("\"שלום\"").map { it.displayName })
        assertNull("restore clears the #475 mark", marks.userDeleted("a.ogg"))
        assertNotNull("the .md is marked so the worker writes the text back", marks.dirty("a.ogg"))
        assertEquals(listOf("restore"), queued.toList())
        assertNull(find("a.ogg", TrashKind.TRANSCRIPT))
        assertNull(text("a.ogg", TrashKind.TRANSCRIPT))
    }

    @Test
    fun `T2 - a summary round trip is byte-identical and searchable, and the transcript was never touched`() = runBlocking {
        transcript("a.ogg"); summary("a.ogg")
        val before = db.summaryDao().summary("a.ogg")

        delete("a.ogg", Page.Summaries)
        assertNull(db.summaryDao().summary("a.ogg"))
        assertNotNull(find("a.ogg", TrashKind.SUMMARY))

        assertEquals(RestoreResult.Restored(), TextTrash.restore(context, sKey()))

        assertEquals(before, db.summaryDao().summary("a.ogg"))
        assertEquals(listOf("a.ogg"), db.summaryDao().search("\"invoice\"").map { it.displayName })
        assertNotNull(db.transcriptDao().findTranscript("a.ogg"))
        assertNull(find("a.ogg", TrashKind.SUMMARY))
    }

    @Test
    fun `T4 - a transcribe-only transcript (no recording) goes through the trash and comes back`() = runBlocking {
        transcript("import.ogg")

        delete("import.ogg", Page.Transcripts)
        assertNotNull(find("import.ogg", TrashKind.TRANSCRIPT))

        assertEquals(RestoreResult.Restored(), TextTrash.restore(context, keyOf("import.ogg", TrashKind.TRANSCRIPT)))
        assertEquals(2, db.transcriptDao().segmentsFor("import.ogg").size)
    }

    @Test
    fun `F15 - a new transcript made since - NewerText, and nothing changed on either side`() = runBlocking {
        transcript("a.ogg")
        delete("a.ogg", Page.Transcripts)
        transcript("a.ogg", listOf("made again"))
        val payload = text("a.ogg", TrashKind.TRANSCRIPT)

        assertEquals(RestoreResult.NewerText, TextTrash.restore(context, tKey()))

        assertEquals(listOf("made again"), db.transcriptDao().segmentsFor("a.ogg").map { it.text })
        assertEquals(payload, text("a.ogg", TrashKind.TRANSCRIPT))
        assertEquals(TrashState.IN_TRASH, find("a.ogg", TrashKind.TRANSCRIPT)!!.state)
    }

    @Test
    fun `F15 - a queued run for the name counts as newer too`() = runBlocking {
        transcript("a.ogg")
        delete("a.ogg", Page.Transcripts)
        db.transcriptDao().upsertTranscript(TranscriptEntry("a.ogg", TranscriptState.QUEUED))

        assertEquals(RestoreResult.NewerText, TextTrash.restore(context, tKey()))
        assertNotNull(find("a.ogg", TrashKind.TRANSCRIPT))
    }

    @Test
    fun `F15 - a new summary since - NewerText`() = runBlocking {
        summary("a.ogg")
        delete("a.ogg", Page.Summaries)
        summary("a.ogg", "a newer card")

        assertEquals(RestoreResult.NewerText, TextTrash.restore(context, sKey()))
        assertEquals("a newer card", db.summaryDao().summary("a.ogg")!!.searchText)
    }

    @Test
    fun `a journal RESTORING left by the caller goes back to IN_TRASH when the restore is refused`() = runBlocking {
        transcript("a.ogg")
        delete("a.ogg", Page.Transcripts)
        transcript("a.ogg", listOf("made again"))
        trash.setState("a.ogg", TrashKind.TRANSCRIPT, find("a.ogg", TrashKind.TRANSCRIPT)!!.trashedAt, TrashState.RESTORING, 3L)

        assertEquals(RestoreResult.NewerText, TextTrash.restore(context, tKey()))
        assertEquals(TrashState.IN_TRASH, find("a.ogg", TrashKind.TRANSCRIPT)!!.state)
    }

    @Test
    fun `a payload this build cannot read - Unknown, the entry and payload kept`() = runBlocking {
        trash.put(textEntry("a.ogg", TrashKind.TRANSCRIPT))
        trash.putText(TrashTextEntry("a.ogg", TrashKind.TRANSCRIPT, "{\"v\":99}", 1L))

        assertEquals(RestoreResult.Unknown, TextTrash.restore(context, tKey()))
        assertNotNull(find("a.ogg", TrashKind.TRANSCRIPT))
        assertNotNull(text("a.ogg", TrashKind.TRANSCRIPT))
        assertNull(db.transcriptDao().findTranscript("a.ogg"))
    }

    @Test
    fun `an entry being emptied, or unrecognised, is not restored`() = runBlocking {
        transcript("a.ogg")
        delete("a.ogg", Page.Transcripts)
        trash.setState("a.ogg", TrashKind.TRANSCRIPT, find("a.ogg", TrashKind.TRANSCRIPT)!!.trashedAt, TrashState.EMPTYING, 3L)

        assertEquals(RestoreResult.Unknown, TextTrash.restore(context, tKey()))
        assertNull(db.transcriptDao().findTranscript("a.ogg"))
        assertNotNull(text("a.ogg", TrashKind.TRANSCRIPT))
    }

    @Test
    fun `restore of a key not in the trash, or of a recording key - NotInTrash`() = runBlocking {
        assertEquals(RestoreResult.NotInTrash, TextTrash.restore(context, tKey()))
        assertEquals(RestoreResult.NotInTrash, TextTrash.restore(context, TrashKey("a.ogg", TrashKind.RECORDING, 0L)))
    }

    // --- review round 1 (rv-trash-d.md) ---

    @Test
    fun `M1 - a merge retire leaves the trashed text to expire normally`() = runBlocking {
        transcript("a.ogg")
        delete("a.ogg", Page.Transcripts)

        TranscriptCascade.deleteFor(context, listOf("a.ogg"), CascadeReason.MERGE_RETIRE_AFTER_CARRY)

        assertNotNull(find("a.ogg", TrashKind.TRANSCRIPT))
        assertNotNull(text("a.ogg", TrashKind.TRANSCRIPT))
    }

    @Test
    fun `M2 - a text whose recording was in the library at the delete is not restored once the recording is gone`() = runBlocking {
        val uri = android.net.Uri.parse("content://tree/rec/doc/r.ogg")
        com.baba.callvault.data.recordings.RecordingCatalog.recordLocal(context, "r.ogg", uri, 10L, 1L, com.baba.callvault.data.recordings.db.RecordingOrigin.RECORDED)
        transcript("r.ogg"); summary("r.ogg")
        delete("r.ogg", Page.Transcripts)
        delete("r.ogg", Page.Summaries)
        com.baba.callvault.data.recordings.RecordingCatalog.forgetName(context, "r.ogg")

        assertEquals(RestoreResult.NotInTrash, TextTrash.restore(context, keyOf("r.ogg", TrashKind.TRANSCRIPT)))
        assertEquals(RestoreResult.NotInTrash, TextTrash.restore(context, keyOf("r.ogg", TrashKind.SUMMARY)))
        assertNull("no orphan transcript", db.transcriptDao().findTranscript("r.ogg"))
        assertNull("no orphan summary", db.summaryDao().summary("r.ogg"))
        assertNotNull("the entry is kept to expire", find("r.ogg", TrashKind.TRANSCRIPT))

        com.baba.callvault.data.recordings.RecordingCatalog.recordLocal(context, "r.ogg", uri, 10L, 1L, com.baba.callvault.data.recordings.db.RecordingOrigin.RECORDED)
        assertEquals("back in the library (un-merge, a restored recording): restorable", RestoreResult.Restored(), TextTrash.restore(context, keyOf("r.ogg", TrashKind.TRANSCRIPT)))
    }

    @Test
    fun `LOW - a row trashed while RUNNING comes back QUEUED, never stuck running`() = runBlocking {
        transcript("a.ogg")
        db.transcriptDao().upsertTranscript(TranscriptEntry("a.ogg", TranscriptState.RUNNING, "base-q5", null, 77L, null))
        delete("a.ogg", Page.Transcripts)

        assertEquals(RestoreResult.Restored(), TextTrash.restore(context, tKey()))

        assertEquals(TranscriptState.QUEUED, db.transcriptDao().findTranscript("a.ogg")!!.state)
    }

    // --- delete for good, and the cascade (F14) ---

    @Test
    fun `deleteForever removes the payload and the entry, and a restore after it is NotInTrash`() = runBlocking {
        transcript("a.ogg")
        delete("a.ogg", Page.Transcripts)

        val key = tKey()
        assertTrue(TextTrash.deleteForever(context, key))

        assertNull(find("a.ogg", TrashKind.TRANSCRIPT))
        assertNull(text("a.ogg", TrashKind.TRANSCRIPT))
        assertFalse("a second call finds nothing", TextTrash.deleteForever(context, key))
        assertEquals(RestoreResult.NotInTrash, TextTrash.restore(context, key))
    }

    @Test
    fun `F14 - the recording deleted for good takes its trashed text and text entries, and leaves a recording entry to part A`() = runBlocking {
        transcript("a.ogg"); summary("a.ogg")
        delete("a.ogg", Page.Transcripts)
        delete("a.ogg", Page.Summaries)
        trash.put(textEntry("a.ogg", TrashKind.RECORDING))
        transcript("b.ogg")
        delete("b.ogg", Page.Transcripts)

        val key = tKey()
        TranscriptCascade.deleteFor(context, listOf("a.ogg"), CascadeReason.USER_DELETE)

        assertNull(text("a.ogg", TrashKind.TRANSCRIPT))
        assertNull(text("a.ogg", TrashKind.SUMMARY))
        assertNull(find("a.ogg", TrashKind.TRANSCRIPT))
        assertNull(find("a.ogg", TrashKind.SUMMARY))
        assertNotNull("the recording entry is part A's", find("a.ogg", TrashKind.RECORDING))
        assertNotNull("another name's trash is untouched", text("b.ogg", TrashKind.TRANSCRIPT))
        assertEquals("restore after the recording was deleted for good", RestoreResult.NotInTrash, TextTrash.restore(context, key))
    }

    @Test
    fun `F14 - the retention clean-up spares a starred call's trashed text with the rest of its data`() = runBlocking {
        transcript("a.ogg")
        delete("a.ogg", Page.Transcripts)
        db.favouriteDao().add("a.ogg")

        TranscriptCascade.deleteFor(context, listOf("a.ogg"), CascadeReason.RETENTION_DELETE)

        assertNotNull(text("a.ogg", TrashKind.TRANSCRIPT))
    }

    private fun textEntry(name: String, kind: TrashKind) = TrashEntry(
        displayName = name, kind = kind, state = TrashState.IN_TRASH, hidesName = false, trashedAt = 1L, keepDays = 30,
        localPlacement = LocalPlacement.NONE, origLocalUri = null, localParentUri = null, trashLocalUri = null, localSize = null,
        localModified = null, driveUri = null, driveSize = null, driveModified = null, sidecarUris = "", catalogJson = null,
        label = null, appKey = null, durationMs = null, bytes = 0, lastTryAt = 0,
    )

    private companion object {
        const val NOW = 1_000_000L
    }
}
