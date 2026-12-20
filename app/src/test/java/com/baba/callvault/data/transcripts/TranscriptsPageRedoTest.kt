/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.testing.SourceBlock
import com.baba.callvault.transcription.QueueTestKit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * G10 §11 Small (F) `TranscriptsPageRedoTest` (§7.2, N2-134, H7): a "Transcribe again" that is queued or running keeps its old
 * words readable in Ready (and in working), and the Delete it newly exposes cancels the new run, stores and restores nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptsPageRedoTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = TranscriptDatabase.get(context).transcriptDao()

    @Before
    fun setUp() {
        QueueTestKit.reset(context, rows = NAMES)
        TextDeleteTestKit.reset(context)
        context.getSharedPreferences(BACKUP_FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        QueueTestKit.reset(context, rows = NAMES)
        TextDeleteTestKit.reset(context)
        context.getSharedPreferences(BACKUP_FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun entry(name: String, state: TranscriptState) = TranscriptEntry(displayName = name, state = state)

    // ---- the grouping table ----

    @Test
    fun `queued or running with no backup is working only`() {
        val groups = TranscriptsPage.group(listOf(entry(A, TranscriptState.QUEUED), entry(B, TranscriptState.RUNNING)), redoNames = emptySet())
        assertEquals(listOf(A, B), groups.working.map { it.displayName })
        assertTrue(groups.ready.isEmpty())
    }

    @Test
    fun `queued or running with a backup is working AND ready, openable`() {
        val groups = TranscriptsPage.group(
            listOf(entry(A, TranscriptState.QUEUED), entry(B, TranscriptState.RUNNING), entry(C, TranscriptState.DONE)),
            redoNames = setOf(A, B),
        )
        assertEquals(listOf(A, B), groups.working.map { it.displayName })
        assertEquals("input order kept", listOf(A, B, C), groups.ready.map { it.displayName })
    }

    @Test
    fun `an unread backup read is working only`() {
        val groups = TranscriptsPage.group(listOf(entry(A, TranscriptState.QUEUED)), redoNames = null)
        assertEquals(listOf(A), groups.working.map { it.displayName })
        assertTrue(groups.ready.isEmpty())
    }

    @Test
    fun `a backup only puts a working row in ready, never a failed one`() {
        val groups = TranscriptsPage.group(listOf(entry(A, TranscriptState.FAILED)), redoNames = setOf(A))
        assertTrue(groups.ready.isEmpty())
        assertEquals(listOf(A), groups.failed.map { it.displayName })
    }

    @Test
    fun `select-all never picks a redo row (its words are being replaced)`() {
        val groups = TranscriptsPage.group(listOf(entry(A, TranscriptState.QUEUED), entry(C, TranscriptState.DONE)), redoNames = setOf(A))
        assertEquals(setOf(C), groups.selectableNames())
    }

    // ---- the Ready count (K-M1, G-L1): DONE rows only, the hub's number ----

    @Test
    fun `the Ready count equals the hub's count while a redo is open`() = runBlocking {
        val dao = TranscriptDatabase.get(context).transcriptDao()
        dao.upsertTranscript(entry(A, TranscriptState.QUEUED))
        dao.upsertTranscript(entry(B, TranscriptState.DONE))
        dao.upsertTranscript(entry(C, TranscriptState.DONE))
        TranscribeAgainBackup.save(context, entry(A, TranscriptState.DONE))
        val entries = dao.allTranscripts()

        val groups = TranscriptsPage.group(entries, redoNames = TranscriptRedo.names(context, entries))

        assertEquals("the redo row is listed in Ready", 3, groups.ready.size)
        assertEquals(LibraryCounts.transcribed(context).first(), groups.readyCount)
        assertEquals(2, groups.readyCount)
    }

    @Test
    fun `the Ready header counts readyCount`() {
        val screen = SourceBlock.file("ui/screens/TranscriptsScreen.kt")
        assertTrue("the header counts every Ready row, redo rows included", screen.contains("R.string.home_transcripts_count, groups.readyCount"))
        assertFalse(screen.contains("R.string.home_transcripts_count, groups.ready.size"))
    }

    // ---- the backup read ----

    @Test
    fun `redoNames are the working rows with a kept-aside transcript`() = runBlocking {
        TranscribeAgainBackup.save(context, entry(A, TranscriptState.DONE))
        TranscribeAgainBackup.save(context, entry(C, TranscriptState.DONE))
        val entries = listOf(entry(A, TranscriptState.QUEUED), entry(B, TranscriptState.RUNNING), entry(C, TranscriptState.DONE))

        assertEquals(setOf(A), TranscriptRedo.names(context, entries))
    }

    @Test
    fun `an unreadable backup is unread, never none`() = runBlocking {
        context.getSharedPreferences(BACKUP_FILE, Context.MODE_PRIVATE).edit().putInt(A, 1).commit()
        assertNull(TranscriptRedo.names(context, listOf(entry(A, TranscriptState.QUEUED))))
        assertNull(TranscriptRedo.isOpen(context, A))
    }

    @Test
    fun `the Delete dialog knows when a redo is open`() = runBlocking {
        dao.upsertTranscript(entry(A, TranscriptState.QUEUED))
        dao.upsertTranscript(entry(B, TranscriptState.DONE))
        TranscribeAgainBackup.save(context, entry(A, TranscriptState.DONE))
        TranscribeAgainBackup.save(context, entry(B, TranscriptState.DONE))

        assertEquals(true, TranscriptRedo.isOpen(context, A))
        assertEquals("a finished row is not a redo", false, TranscriptRedo.isOpen(context, B))
        assertEquals("no row", false, TranscriptRedo.isOpen(context, C))
    }

    // ---- the redo Delete, through the real Transcribe again, scheduler and LibraryTextDeleter ----

    @Test
    fun `deleting a queued redo cancels the new run and leaves nothing to store or restore`() = runBlocking {
        QueueTestKit.startWorkManager(workManagerRule, QueueTestKit.Script())
        dao.upsertTranscript(TranscriptEntry(A, TranscriptState.DONE, "m", "en", 1L, null))
        dao.replaceSegments(A, listOf(TranscriptSegmentEntry(displayName = A, startMs = 0L, endMs = 1000L, text = "old words")))
        TranscribeAgain.start(context, A, language = null, service = null, deleteSummary = false)
        assertEquals("the redo was not queued", TranscriptState.QUEUED, dao.findTranscript(A)?.state)
        assertTrue(QueueTestKit.tapInfos(context, A).any { !it.state.isFinished })
        assertEquals(setOf(A), TranscriptRedo.names(context, listOf(dao.findTranscript(A)!!)))

        val seq = LibraryTextDeleter.delete(context, listOf(A), LibraryRowActions.Page.Transcripts)
        withTimeout(10_000) { LibraryTextDeleter.results.first { queued -> queued.any { it.seq == seq } } }

        assertTrue("the new run was not cancelled", QueueTestKit.tapInfos(context, A).all { it.state == WorkInfo.State.CANCELLED })
        assertNull("the transcript row is still there", dao.findTranscript(A))
        assertNull("the backup survived the delete, so a later stop could restore deleted text", TranscribeAgainBackup.peek(context, A))
        assertFalse("something was restored", TranscribeAgainBackup.restore(context, dao, A))
        assertNull(dao.findTranscript(A))
    }

    @Test
    fun `a failed row says Only in Drive when the tap found the call there`() {
        val failed = TranscriptEntry(A, TranscriptState.FAILED, errorMessage = com.baba.callvault.transcription.RunnerSkipLines.FAILED_DRIVE_ONLY)
        assertEquals(com.baba.callvault.R.string.transcript_failed_drive_only, com.baba.callvault.ui.screens.failureCauseLabelOf(failed))
        assertNull(com.baba.callvault.ui.screens.failureCauseLabelOf(TranscriptEntry(A, TranscriptState.FAILED, errorMessage = "decode failed")))
        val rows = SourceBlock.after("ui/screens/TranscriptsScreen.kt", Regex("""fun LazyListScope\.transcriptRows\("""))
        assertTrue("the row does not show the failure cause", rows.contains("failureCauseLabelOf("))
    }

    // ---- the screen wiring (source text, brace-matched) ----

    @Test
    fun `the page passes the redo names, and the ready rows keep keys apart from working`() {
        // #690 moved the page's grouping out of HomeScreen into LibrarySources, shared with the collection tabs.
        val sources = SourceBlock.file("ui/screens/LibrarySources.kt")
        assertTrue("the page sources do not pass the redo names to the grouping", Regex("""TranscriptsPage\.group\([^)]*redoNames\s*=""").containsMatchIn(sources))
        val screen = SourceBlock.file("ui/screens/TranscriptsScreen.kt")
        val rows = SourceBlock.after(screen, Regex("""fun LazyListScope\.transcriptRows\("""), "transcriptRows")
        assertTrue("the row key does not carry the group (a redo row in two groups would crash the list): $rows", rows.contains("keyPrefix"))
        assertTrue("a redo row in Ready does not get the finished-row menu", rows.contains("asReady"))
    }

    @Test
    fun `the Delete dialog says the new transcription is cancelled when a redo is open`() {
        val dialog = SourceBlock.after("ui/screens/HomeScreen.kt", Regex("""deleteTranscriptFor\?\.let\s*\{\s*displayName\s*->"""))
        assertTrue("the dialog does not ask whether a redo is open", dialog.contains("TranscriptRedo.isOpen("))
        assertTrue("the dialog never says the new run is cancelled", dialog.contains("R.string.transcript_delete_confirm_redo"))
    }

    private companion object {
        const val A = "20261120_101500_in_a.ogg"
        const val B = "20261120_111500_in_b.ogg"
        const val C = "20261120_121500_in_c.ogg"
        val NAMES = listOf(A, B, C)
        const val BACKUP_FILE = "cv_transcribe_again"
    }
}
