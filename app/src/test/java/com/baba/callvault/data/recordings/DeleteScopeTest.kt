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
import io.mockk.mockkObject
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
 * BabApps #431 round 3, C1 (CRITICAL): what a delete the user made covers, on every path. A single-copy delete that is refused or
 * interrupted must never become a whole-call delete at the next start; the data goes only with the LAST copy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeleteScopeTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val authority = "delete.scope"
    private val a = "20240101_101010.000+0200_in_0501111111.ogg"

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
        RecordingDatabase.get(context).pendingUserDeleteDao().clear(RecordingDatabase.get(context).pendingUserDeleteDao().names())
        TwoFoldersProvider.files += listOf("dev/$a", "drive/$a")
        dao.upsert(RecordingEntry(a, localUri = uri("dev", a).toString(), driveUri = uri("drive", a).toString(), localSizeBytes = 100L, driveSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        tdb.noteDao().upsertNote(RecordingNoteEntry(a, "note", 1L))
        tdb.favouriteDao().add(a)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        TranscriptCascade.deleteFor(context, listOf(a), CascadeReason.USER_DELETE)
        RecordingDatabase.get(context).pendingUserDeleteDao().clear(listOf(a))
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    private fun item() = RecordingItem(uri = uri("dev", a), displayName = a, sizeBytes = 100L, lastModified = 1_000L, direction = null, displayDate = null, startedAtMillis = null, number = null)

    private suspend fun assertDriveCopyAndDataIntact() {
        assertTrue("the Drive copy is still there", "drive/$a" in TwoFoldersProvider.files)
        val row = dao.findByName(a)
        assertNotNull("the row is kept", row)
        assertNotNull("the Drive copy is still tracked", row!!.driveUri)
        assertEquals("note", tdb.noteDao().note(a)?.text)
        assertTrue("the star is kept", tdb.favouriteDao().isFavourite(a))
    }

    @Test
    fun `a refused Device-only delete, then the app restarts - the Drive copy and every bit of data stay`() = runBlocking {
        TwoFoldersProvider.refuse += "dev/$a"

        val outcome = RecordingDeleter.deleteCopies(context, listOf(uri("dev", a)))
        RecordingDeleter.drain(context) // the next app start

        assertEquals(1, outcome.survivors.size)
        assertDriveCopyAndDataIntact()
    }

    @Test
    fun `a process death between the row write and the delete - the restart finishes only the copy the user chose`() = runBlocking {
        mockkObject(RecordingsRepository)
        every { RecordingsRepository.deleteOne(any(), any(), any(), any(), any()) } throws Error("the process died")
        runCatching { RecordingDeleter.deleteCopies(context, listOf(uri("dev", a))) }
        unmockkAll()

        RecordingDeleter.drain(context) // the next app start

        assertTrue("the copy the user chose is gone", "dev/$a" !in TwoFoldersProvider.files)
        assertDriveCopyAndDataIntact()
        assertNull("and it left the row without a device copy", dao.findByName(a)!!.localUri)
    }

    @Test
    fun `a refused whole-recording delete is not finished silently at the next start`() = runBlocking {
        TwoFoldersProvider.refuse += "drive/$a"

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item())) // the dialog says the Drive copy is kept
        RecordingDeleter.drain(context)

        assertEquals(1, outcome.survivors.size)
        assertTrue("drive/$a" in TwoFoldersProvider.files)
        assertNotNull(dao.findByName(a)?.driveUri)
        assertEquals("note", tdb.noteDao().note(a)?.text)
    }

    @Test
    fun `deleting the last copy still cleans everything up`() = runBlocking {
        val first = RecordingDeleter.deleteCopies(context, listOf(uri("dev", a)))
        assertTrue(first.isComplete)
        assertEquals("data stays while a copy is left", "note", tdb.noteDao().note(a)?.text)

        val second = RecordingDeleter.deleteCopies(context, listOf(uri("drive", a)))

        assertTrue(second.isComplete)
        assertNull(dao.findByName(a))
        assertNull(tdb.noteDao().note(a))
        assertEquals(emptySet<String>(), RecordingDeleter.pendingNames(context))
    }

    @Test
    fun `a single-copy delete that throws does not crash the caller and leaves the other copy alone`() = runBlocking {
        mockkObject(RecordingsRepository)
        every { RecordingsRepository.deleteOne(any(), any(), any(), any(), any()) } throws IllegalStateException("provider blew up")

        val outcome = RecordingDeleter.deleteCopies(context, listOf(uri("dev", a)))

        assertTrue(outcome.failed)
        assertDriveCopyAndDataIntact()
    }

    // ---- round 4, L1: the identity stored with the copy
    private suspend fun writePending(copyUris: String) =
        RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(listOf(com.baba.callvault.data.recordings.db.PendingUserDeleteEntry(a, System.currentTimeMillis(), copyUris)))

    @Test
    fun `a pending copy whose catalog row now holds a different file is dropped, never deleted`() = runBlocking {
        writePending("${uri("dev", a)}\t100")
        // A new file took the same path: same URI, another size.
        dao.upsert(dao.findByName(a)!!.copy(localSizeBytes = 555L))

        RecordingDeleter.drain(context)

        assertTrue("the file at that path is untouched", "dev/$a" in TwoFoldersProvider.files)
        assertTrue(RecordingDeleter.pendingNames(context).isEmpty())
        assertDriveCopyAndDataIntact()
    }

    @Test
    fun `a pending copy with no stored identity is dropped, never deleted`() = runBlocking {
        writePending(uri("dev", a).toString()) // a line from before identities: no size

        RecordingDeleter.drain(context)

        assertTrue("dev/$a" in TwoFoldersProvider.files)
        assertTrue(RecordingDeleter.pendingNames(context).isEmpty())
    }

    @Test
    fun `a pending copy whose URI has no catalog row any more is dropped`() = runBlocking {
        writePending("${uri("dev", "other.ogg")}\t100")

        RecordingDeleter.drain(context)

        assertTrue("dev/$a" in TwoFoldersProvider.files)
        assertTrue(RecordingDeleter.pendingNames(context).isEmpty())
    }

    // ---- lows row 28: identity is size AND last-modified
    @Test
    fun `a pending copy whose file kept its size but changed its last-modified is dropped, never deleted`() = runBlocking {
        writePending(RecordingDeleter.PendingCopy.line(uri("dev", a).toString(), 100L, 1_000L))
        dao.upsert(dao.findByName(a)!!.copy(lastModified = 2_000L)) // another file of the same size took the path

        RecordingDeleter.drain(context)

        assertTrue("the file at that path is untouched", "dev/$a" in TwoFoldersProvider.files)
        assertTrue(RecordingDeleter.pendingNames(context).isEmpty())
        assertDriveCopyAndDataIntact()
    }

    @Test
    fun `a pending copy with the same size and last-modified is finished`() = runBlocking {
        writePending(RecordingDeleter.PendingCopy.line(uri("dev", a).toString(), 100L, 1_000L))

        RecordingDeleter.drain(context)

        assertTrue("the chosen copy is gone", "dev/$a" !in TwoFoldersProvider.files)
        assertTrue("the other copy stays", "drive/$a" in TwoFoldersProvider.files)
    }

    @Test
    fun `the stored line round-trips and an older build reads it as no size, never as a wider scope`() {
        val line = RecordingDeleter.PendingCopy.line("content://x/doc", 100L, 1_000L)
        assertEquals(RecordingDeleter.PendingCopy("content://x/doc", 100L, 1_000L), RecordingDeleter.PendingCopy.parse(line))
        assertEquals(RecordingDeleter.PendingCopy("content://x/doc", 100L, null), RecordingDeleter.PendingCopy.parse("content://x/doc\t100"))
        // The old parser: two tab-separated fields, size = second field as a Long. "100:1000" is not one, so size is null there.
        assertEquals(2, line.split('\t').size)
        assertNull(line.split('\t')[1].toLongOrNull())
    }

    // ---- lows r2 rows 28/48: the rescan reader and unparseable records
    @Test
    fun `the rescan reader also needs the last-modified to match`() = runBlocking {
        writePending(RecordingDeleter.PendingCopy.line(uri("dev", a).toString(), 100L, 1_000L))
        val row = dao.findByName(a)!!
        val scope = RecordingDeleter.pendingScopes(context).getValue(a)

        assertTrue(RecordingDeleter.covers(scope, row.localUri!!, row))
        assertFalse(RecordingDeleter.covers(scope, row.localUri!!, row.copy(lastModified = 2_000L)))
    }

    @Test
    fun `a narrow record whose lines all fail to parse covers nothing, never the whole recording`() = runBlocking {
        writePending("garbage-line-without-tab")
        val row = dao.findByName(a)!!
        val scope = RecordingDeleter.pendingScopes(context).getValue(a)

        assertFalse(RecordingDeleter.covers(scope, row.localUri!!, row))
        assertFalse(RecordingDeleter.covers(scope, row.driveUri!!, row))
    }

    @Test
    fun `a whole-recording record still covers every copy`() = runBlocking {
        writePending("")
        val row = dao.findByName(a)!!
        assertTrue(RecordingDeleter.covers(RecordingDeleter.pendingScopes(context).getValue(a), row.localUri!!, row))
    }

    @Test
    fun `a legacy size-only narrow record older than 24 hours is dropped, not acted on`() = runBlocking {
        val old = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000
        RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(listOf(
            com.baba.callvault.data.recordings.db.PendingUserDeleteEntry(a, old, "${uri("dev", a)}\t100"),
        ))

        RecordingDeleter.drain(context)

        assertTrue("dev/$a" in TwoFoldersProvider.files)
        assertTrue(RecordingDeleter.pendingNames(context).isEmpty())
    }

    // ---- lows row 48: an old narrow record is still finished against its identity
    @Test
    fun `a narrow delete older than 24 hours is still finished, a whole one is dropped`() = runBlocking {
        val old = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000
        RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(listOf(
            com.baba.callvault.data.recordings.db.PendingUserDeleteEntry(a, old, RecordingDeleter.PendingCopy.line(uri("dev", a).toString(), 100L, 1_000L)),
        ))

        RecordingDeleter.drain(context)

        assertTrue("the chosen copy is gone", "dev/$a" !in TwoFoldersProvider.files)
        assertTrue("the other copy stays", "drive/$a" in TwoFoldersProvider.files)
        assertTrue(RecordingDeleter.pendingNames(context).isEmpty())
    }
}
