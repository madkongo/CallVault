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
import com.baba.callvault.data.recordings.db.PendingUserDeleteEntry
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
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
 * BabApps #431 follow-up: a provider that cannot ANSWER is not a file that is GONE. `DocumentFile.exists()` returned false for any
 * provider error and the deleter read that as "already deleted", so a lost grant, an unmounted card, a Drive glitch or a provider that
 * was not ready at boot removed the user's data while the file survived. Now only a FileNotFoundException or an empty answer is gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeleteUnknownTest {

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
        val pending = RecordingDatabase.get(context).pendingUserDeleteDao()
        pending.clear(pending.names())
        TwoFoldersProvider.files += listOf("dev/$a", "drive/$a")
        dao.upsert(RecordingEntry(a, localUri = uri("dev", a).toString(), driveUri = uri("drive", a).toString(), localSizeBytes = 100L, driveSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        tdb.noteDao().upsertNote(RecordingNoteEntry(a, "note", 1L))
        tdb.favouriteDao().add(a)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        TranscriptCascade.deleteFor(context, listOf(a), CascadeReason.USER_DELETE)
        RecordingDatabase.get(context).pendingUserDeleteDao().clear(listOf(a))
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    private fun item() = RecordingItem(uri = uri("dev", a), displayName = a, sizeBytes = 100L, lastModified = 1_000L, direction = null, displayDate = null, startedAtMillis = null, number = null)

    private suspend fun assertEverythingKept() {
        assertTrue("both files are still there", "dev/$a" in TwoFoldersProvider.files && "drive/$a" in TwoFoldersProvider.files)
        assertNotNull("the row is kept", dao.findByName(a))
        assertEquals("note", tdb.noteDao().note(a)?.text)
        assertTrue("the star is kept", tdb.favouriteDao().isFavourite(a))
    }

    @Test
    fun `a provider that throws on the query keeps the files, the row and the data of a whole delete, and the record stays`() = runBlocking {
        TwoFoldersProvider.failQuery += listOf("dev/$a", "drive/$a")

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertFalse("not complete", outcome.isComplete)
        assertTrue("the dialog lists the copies", outcome.survivors.isNotEmpty())
        assertEverythingKept()
        assertTrue("the drain keeps the record", a in RecordingDeleter.pendingNames(context))
    }

    @Test
    fun `a provider that throws on the query keeps everything for a single-copy delete too`() = runBlocking {
        TwoFoldersProvider.failQuery += "dev/$a"

        val outcome = RecordingDeleter.deleteCopies(context, listOf(uri("dev", a)))

        assertEquals(1, outcome.survivors.size)
        assertEverythingKept()
        assertTrue(a in RecordingDeleter.pendingNames(context))
    }

    @Test
    fun `a provider that says the document is not found is deleted as before`() = runBlocking {
        TwoFoldersProvider.notFoundThrows += listOf("dev/$a", "drive/$a")

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertTrue(outcome.isComplete)
        assertNull(dao.findByName(a))
        assertNull(tdb.noteDao().note(a))
    }

    @Test
    fun `a document that is no longer in the provider is gone, as before`() = runBlocking {
        TwoFoldersProvider.files -= setOf("dev/$a", "drive/$a")

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertTrue(outcome.isComplete)
        assertNull(dao.findByName(a))
    }

    @Test
    fun `the app-start drain with a provider that is not ready deletes nothing, and finishes the delete when it is ready`() = runBlocking {
        RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(listOf(PendingUserDeleteEntry(a, System.currentTimeMillis())))
        TwoFoldersProvider.failQuery += listOf("dev/$a", "drive/$a") // boot: the provider is not answering yet

        RecordingDeleter.drain(context)

        assertEverythingKept()
        assertTrue("the record waits for the next drain", a in RecordingDeleter.pendingNames(context))

        TwoFoldersProvider.failQuery.clear() // the provider is ready
        RecordingDeleter.drain(context)

        assertTrue("now the delete the user asked for is finished", TwoFoldersProvider.files.none { it.endsWith(a) })
        assertNull(dao.findByName(a))
        assertTrue(RecordingDeleter.pendingNames(context).isEmpty())
    }

    // ---- round 2
    @Test
    fun `an unreachable copy is marked unknown in the outcome and a refused one is not`() = runBlocking {
        TwoFoldersProvider.failQuery += "dev/$a"
        TwoFoldersProvider.refuse += "drive/$a"

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertTrue(outcome.survivors.single { it.kind == RecordingDeleter.CopyKind.DEVICE }.unknown)
        assertFalse(outcome.survivors.single { it.kind == RecordingDeleter.CopyKind.DRIVE }.unknown)
    }

    @Test
    fun `the words for an unreachable copy exist in every locale and never say refused or kept`() {
        val res = java.io.File("src/main/res")
        val en = java.io.File(res, "values/strings_user_data.xml").readText()
        for (key in listOf("delete_drive_copy_unreachable", "delete_device_copy_unreachable")) {
            val line = en.lines().single { it.contains("name=\"$key\"") }
            assertTrue(line, !line.contains("kept") && !line.contains("refused"))
            val missing = res.listFiles { f -> f.name.startsWith("values-") }!!.filter { d ->
                java.io.File(d, "strings_user_data.xml").takeIf { it.isFile }?.readText()?.contains("name=\"$key\"") != true
            }.map { it.name }.filter { java.io.File(res, "$it/strings_user_data.xml").isFile }
            assertEquals("locales without $key", emptyList<String>(), missing)
        }
    }

    @Test
    fun `a cloud provider that says not found with no validated network is unknown, and deleted with one`() = runBlocking {
        TwoFoldersProvider.notFoundThrows += listOf("dev/$a", "drive/$a")
        com.baba.callvault.system.storage.DocumentProbe.networkValidated = { false }

        val offline = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertFalse(offline.isComplete)
        assertNotNull("kept: not found while offline proves nothing", dao.findByName(a))
        assertEquals("note", tdb.noteDao().note(a)?.text)
        assertTrue(a in RecordingDeleter.pendingNames(context))

        com.baba.callvault.system.storage.DocumentProbe.networkValidated = { true }
        RecordingDeleter.drain(context)

        assertNull(dao.findByName(a))
    }

    @Test
    fun `an empty answer that carries loading or error is unknown, not missing`() = runBlocking {
        TwoFoldersProvider.files -= setOf("dev/$a", "drive/$a")
        TwoFoldersProvider.loadingEmpty += "dev/$a"
        TwoFoldersProvider.errorEmpty += "drive/$a"

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertFalse(outcome.isComplete)
        assertTrue(outcome.survivors.all { it.unknown })
        assertNotNull(dao.findByName(a))
        assertEquals("note", tdb.noteDao().note(a)?.text)
    }
}
