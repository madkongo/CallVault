/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.every
import io.mockk.unmockkAll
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-064, BabApps #188 part 3, N2-121 and #258 (BabApps #431): the user's delete with the bookkeeping per copy. Real catalog,
 * real databases, a real content provider for the two folders; only the refusal of one document is scripted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingDeleterTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val authority = "two.folders"
    private val a = "20240101_101010.000+0200_in_0501111111.ogg"
    private val b = "20240102_101010.000+0200_in_0502222222.ogg"

    private fun uri(root: String, name: String) = "content://$authority/tree/$root/document/$root%2F$name".toUri()

    @Before
    fun setUp(): Unit = runBlocking {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri("content://$authority/tree/drive".toUri())
        }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        listOf(a, b).forEach { n ->
            TwoFoldersProvider.files += listOf("dev/$n", "drive/$n", "dev/${n.substringBeforeLast('.')}.json", "drive/${n.substringBeforeLast('.')}.json")
            dao.upsert(RecordingEntry(n, localUri = uri("dev", n).toString(), driveUri = uri("drive", n).toString(), localSizeBytes = 100L, driveSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
            tdb.noteDao().upsertNote(RecordingNoteEntry(n, "note for $n", 1L))
            tdb.favouriteDao().add(n)
        }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        listOf(a, b).forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        RecordingDatabase.get(context).pendingUserDeleteDao().clear(listOf(a, b))
    }

    private fun item(name: String) = RecordingItem(
        uri = uri("dev", name), displayName = name, sizeBytes = 100L, lastModified = 1_000L, direction = null,
        displayDate = null, startedAtMillis = null, number = null,
    )

    @Test
    fun `a refused Drive copy keeps the row, the star and the transcript, and says which copy is left`() = runBlocking {
        TwoFoldersProvider.refuse += "drive/$a" // the Drive provider will not delete it

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item(a)))

        assertTrue("the device copy went", outcome.deleted)
        assertEquals(listOf(RecordingDeleter.CopyKind.DRIVE), outcome.survivors.map { it.kind })
        val row = dao.findByName(a)
        assertNotNull("the row stays while a copy survives", row)
        assertNull("the device copy is crossed off", row!!.localUri)
        assertNotNull(row.driveUri)
        assertEquals("note for $a", tdb.noteDao().note(a)?.text)
        assertTrue(tdb.favouriteDao().isFavourite(a))
    }

    @Test
    fun `a retry that works takes the last copy and then the data goes`() = runBlocking {
        TwoFoldersProvider.refuse += "drive/$a"
        val first = RecordingDeleter.deleteRecordings(context, listOf(item(a)))
        TwoFoldersProvider.refuse.clear()

        val second = RecordingDeleter.deleteCopies(context, first.survivors.map { it.uri })

        assertTrue(second.isComplete)
        assertNull(dao.findByName(a))
        assertNull(tdb.noteDao().note(a))
        assertFalse(tdb.favouriteDao().isFavourite(a))
    }

    @Test
    fun `when every copy goes the row, the data and the sidecars go with it`() = runBlocking {
        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item(a)))

        assertTrue(outcome.isComplete)
        assertNull(dao.findByName(a))
        assertNull(tdb.noteDao().note(a))
        assertFalse("the audio and its json are gone from both folders", TwoFoldersProvider.files.any { it.contains(a.substringBeforeLast('.')) })
        assertTrue("the other recording is untouched", TwoFoldersProvider.files.any { it.contains(b) })
    }

    @Test
    fun `a refused copy keeps its sidecar too, so the json that holds the star is not lost with a surviving file`() = runBlocking {
        TwoFoldersProvider.refuse += "drive/$a"

        RecordingDeleter.deleteRecordings(context, listOf(item(a)))

        assertTrue("the Drive copy's json stays beside it", TwoFoldersProvider.files.contains("drive/${a.substringBeforeLast('.')}.json"))
    }

    @Test
    fun `five hundred names clean their sidecars with one pass over the batch`() = runBlocking {
        val items = (0 until 500).map { i -> "20240${(i % 9) + 1}01_1010${"%02d".format(i % 60)}.000+0200_in_050$i.ogg" }.distinct().map { n ->
            dao.upsert(RecordingEntry(n, localUri = uri("dev", n).toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
            TwoFoldersProvider.files += "dev/$n"
            item(n)
        }

        TwoFoldersProvider.childrenQueries = 0

        RecordingDeleter.deleteRecordings(context, items)

        assertTrue(items.size > 100)
        assertEquals("the device and Drive folders are each listed once for the whole batch, sidecar clean-up included", 2, TwoFoldersProvider.childrenQueries)
        items.forEach { dao.deleteByName(it.displayName) }
    }

    @Test
    fun `the tap is on record before any file goes, and cleared when the delete finishes`() = runBlocking {
        assertEquals(emptySet<String>(), RecordingDeleter.pendingNames(context))

        RecordingDeleter.deleteRecordings(context, listOf(item(a)))

        assertEquals(emptySet<String>(), RecordingDeleter.pendingNames(context))
    }

    private fun deletedLines() = com.baba.callvault.system.diagnostics.CallDecisionJournal.readForReport(context).orEmpty().lines().filter { "deleted for good:" in it }

    @Test
    fun `701 a user's permanent delete leaves one line with its counts, what is left and the stamps, never the number`() = runBlocking {
        TwoFoldersProvider.refuse += "drive/$b"
        RecordingDeleter.deleteRecordings(context, listOf(item(a), item(b)))
        val said = deletedLines()
        assertEquals("$said", 1, said.size)
        val line = said.single()
        assertTrue(line, "by=USER scope=WHOLE asked=2 " in line && "copies_deleted=3 copies_kept=1" in line)
        assertTrue(line, line.endsWith("stamp=20240101101010000.ogg, stamp=20240102101010000.ogg"))
        assertFalse(line, "0501111111" in line || "0502222222" in line)
    }

    @Test
    fun `701 the after-call delete is told as that, a delete no longer wanted and the trash's own say nothing here`() = runBlocking {
        RecordingDeleter.deleteRecordings(context, listOf(item(a)), stillWanted = { false })
        RecordingDeleter.deleteCopies(context, listOf(uri("drive", a)), recordPending = false, stillWanted = { true }, by = DeletedBy.TRASH)
        assertEquals(emptyList<String>(), deletedLines())
        RecordingDeleter.deleteRecordings(context, listOf(item(b)), stillWanted = { true })
        assertTrue("${deletedLines()}", "by=AFTER_CALL scope=WHOLE asked=1" in deletedLines().single())
    }

    @Test
    fun `701 a recording named by the person's own template shows neither the contact nor the number`() = runBlocking {
        val custom = "Dana Cohen 0501234567 20240103_101010.000+0200.ogg"
        val noStamp = "Dana Cohen 0501234567.ogg"
        listOf(custom, noStamp).forEach { n ->
            TwoFoldersProvider.files += "dev/$n"
            dao.upsert(RecordingEntry(n, localUri = uri("dev", n).toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        }
        RecordingDeleter.deleteRecordings(context, listOf(item(custom), item(noStamp)))
        val line = deletedLines().single()
        assertTrue(line, "copies_deleted=2" in line && "stamp=" in line)
        for (secret in listOf("Dana", "Cohen", "0501234567", "501234567")) assertFalse(line, secret in line)
    }
}
