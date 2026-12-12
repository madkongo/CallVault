/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.PendingUserDeleteEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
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
 * BabApps #557 (a tester, 2.5.2): a recording deleted in a file manager could not be deleted in the app. Android's storage provider says
 * "no such file inside this tree" with an IllegalArgumentException, which the probe read as UNKNOWN, so the dialog said "could not be
 * reached" and Retry never worked. Now a device copy is GONE with two proofs (its own folder lists without the name, and the document
 * says it is missing), and a folder that cannot be read is told as such. Nothing is deleted on one proof alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeleteGoneOutsideAppTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val authority = "com.android.externalstorage.documents" // the missing-file report is trusted only from Android's own storage provider
    private val a = "20240101_101010.000+0200_in_0501111111.ogg"

    private fun uri(root: String, name: String) = "content://$authority/tree/$root/document/$root%2F$name".toUri()

    @Before
    fun setUp(): Unit = runBlocking {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/primary:dev".toUri())
            setDriveFolderUri(null) // a phone-only user, as the reporter
        }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        val pending = RecordingDatabase.get(context).pendingUserDeleteDao()
        pending.clear(pending.names())
        TwoFoldersProvider.files += "primary:dev/$a"
        dao.upsert(RecordingEntry(a, localUri = uri("primary:dev", a).toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        tdb.noteDao().upsertNote(RecordingNoteEntry(a, "note", 1L))
        tdb.favouriteDao().add(a)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        TranscriptCascade.deleteFor(context, listOf(a), CascadeReason.USER_DELETE)
        RecordingDatabase.get(context).pendingUserDeleteDao().clear(listOf(a))
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        TwoFoldersProvider.reset()
    }

    private fun item() = RecordingItem(uri = uri("primary:dev", a), displayName = a, sizeBytes = 100L, lastModified = 1_000L, direction = null, displayDate = null, startedAtMillis = null, number = null)

    /** The user deleted the file in a file manager: it is no longer listed, and asking for it gives Android's missing-file exception. */
    private fun deletedInFileManager(root: String = "primary:dev") {
        TwoFoldersProvider.files -= "$root/$a"
        TwoFoldersProvider.missingFileIae += "$root/$a"
    }

    private suspend fun assertAllGone() {
        assertNull("the row is gone", dao.findByName(a))
        assertNull("the note went with the user's delete", tdb.noteDao().note(a))
        assertFalse("the star went with the user's delete", tdb.favouriteDao().isFavourite(a))
        assertTrue("no pending record is left", RecordingDeleter.pendingNames(context).isEmpty())
    }

    private suspend fun assertAllKept() {
        assertNotNull("the row is kept", dao.findByName(a))
        assertEquals("note", tdb.noteDao().note(a)?.text)
        assertTrue("the star is kept", tdb.favouriteDao().isFavourite(a))
    }

    @Test
    fun `a recording deleted in a file manager is deleted in the app with no dialog`() = runBlocking {
        deletedInFileManager()

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertTrue("complete: no dialog", outcome.isComplete)
        assertAllGone()
    }

    @Test
    fun `a single-copy delete of a file deleted in a file manager completes`() = runBlocking {
        deletedInFileManager()

        val outcome = RecordingDeleter.deleteCopies(context, listOf(uri("primary:dev", a)))

        assertTrue(outcome.isComplete)
        assertAllGone()
    }

    @Test
    fun `Retry completes once the provider answers with the missing-file report`() = runBlocking {
        TwoFoldersProvider.files -= "primary:dev/$a"
        TwoFoldersProvider.failQuery += "primary:dev/$a" // first try: a provider glitch, no answer

        val first = RecordingDeleter.deleteRecordings(context, listOf(item()))
        assertFalse(first.isComplete)
        assertAllKept()

        TwoFoldersProvider.failQuery.clear()
        TwoFoldersProvider.missingFileIae += "primary:dev/$a"
        val retry = RecordingDeleter.deleteCopies(context, first.survivors.map { it.uri }) // what the dialog's Retry does

        assertTrue(retry.isComplete)
        assertAllGone()
    }

    @Test
    fun `the pending-delete drain finishes a file deleted in a file manager`() = runBlocking {
        RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(listOf(PendingUserDeleteEntry(a, System.currentTimeMillis())))
        deletedInFileManager()

        RecordingDeleter.drain(context)

        assertAllGone()
    }

    @Test
    fun `a lost grant keeps everything and says the folder cannot be read`() = runBlocking {
        TwoFoldersProvider.securityQuery += "primary:dev/$a"
        TwoFoldersProvider.failChildren["primary:dev"] = { SecurityException("Permission Denial") }

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertFalse(outcome.isComplete)
        val kept = outcome.survivors.single()
        assertTrue("the folder-unreadable dialog", kept.folderUnreadable)
        assertTrue("its record stays for the drain after a re-grant", kept.unknown)
        assertAllKept()
        assertTrue(a in RecordingDeleter.pendingNames(context))
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("device copy kept as") && log.contains("SecurityException"))
    }

    @Test
    fun `an SD card that is not mounted is never gone, even with the missing-file words`() = runBlocking {
        TwoFoldersProvider.files -= "primary:dev/$a"
        TwoFoldersProvider.noRootIae += "primary:dev/$a"
        TwoFoldersProvider.failChildren["primary:dev"] = { IllegalArgumentException(TwoFoldersProvider.noRootMessage("primary:dev")) }

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertFalse(outcome.isComplete)
        assertAllKept()

        // Even if the listing came back without the name, "No root for" is not a missing file.
        TwoFoldersProvider.failChildren.clear()
        val again = RecordingDeleter.deleteCopies(context, listOf(uri("primary:dev", a)))

        assertFalse(again.isComplete)
        assertTrue("unknown, not folder-unreadable: the folder was listed", again.survivors.single().let { it.unknown && !it.folderUnreadable })
        assertAllKept()
    }

    @Test
    fun `a folder listed without the name but a probe that fails stays unknown`() = runBlocking {
        TwoFoldersProvider.files -= "primary:dev/$a"
        TwoFoldersProvider.failQuery += "primary:dev/$a"

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertFalse(outcome.isComplete)
        assertTrue(outcome.survivors.single().let { it.unknown && !it.folderUnreadable })
        assertAllKept()
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("IllegalStateException") && log.contains("missing-file report false"))
    }

    @Test
    fun `a missing-file report while the folder still lists the name stays unknown`() = runBlocking {
        TwoFoldersProvider.missingFileIae += "primary:dev/$a" // the file is still listed: the two proofs disagree

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertFalse(outcome.isComplete)
        assertAllKept()
    }

    // ---- round 2: the whole folder was deleted in a file manager
    private val devTree = "content://$authority/tree/primary:dev".toUri()
    private val rw = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private fun holdGrant() = context.contentResolver.takePersistableUriPermission(devTree, rw)

    @After
    fun releaseGrant() {
        runCatching { context.contentResolver.releasePersistableUriPermission(devTree, rw) }
    }

    @Test
    fun `a deleted folder whose grant we still hold finishes the delete, as 2_5_1 did`() = runBlocking {
        holdGrant()
        TwoFoldersProvider.files -= "primary:dev/$a"
        TwoFoldersProvider.goneRoots += "primary:dev"

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertTrue("complete: no dialog", outcome.isComplete)
        assertAllGone()
    }

    @Test
    fun `a deleted folder without a held grant stays folder-unreadable`() = runBlocking {
        TwoFoldersProvider.files -= "primary:dev/$a"
        TwoFoldersProvider.goneRoots += "primary:dev"

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertTrue(outcome.survivors.single().folderUnreadable)
        assertAllKept()
    }

    @Test
    fun `a folder whose volume has no root is kept even with a held grant`() = runBlocking {
        holdGrant()
        TwoFoldersProvider.files -= "primary:dev/$a"
        TwoFoldersProvider.goneRoots += "primary:dev"
        TwoFoldersProvider.goneRootWords = "No root for 1234-5678" // an SD card that is not mounted, worded like the missing folder

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertFalse(outcome.isComplete)
        assertAllKept()
    }

    @Test
    fun `a raw not-found No root for a card that is not mounted keeps everything even with a held grant`() = runBlocking {
        holdGrant()
        TwoFoldersProvider.noRootFnfRoots += "primary:dev" // the copy, the tree document and the listing all fail the way an unmounted card does

        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertFalse(outcome.isComplete)
        assertAllKept()
    }

    /** A second recording row whose device copy is at [copy] (another provider or volume), deleted there in a file manager. */
    private suspend fun rowAt(copy: android.net.Uri, docId: String) {
        dao.deleteByName(a)
        dao.upsert(RecordingEntry(a, localUri = copy.toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        TwoFoldersProvider.missingFileIae += docId
    }

    @Test
    fun `a missing-file report from any other provider proves nothing`() = runBlocking {
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, "other.provider")
        val other = "content://other.provider/tree/primary:dev/document/primary:dev%2F$a".toUri()
        TwoFoldersProvider.files -= "primary:dev/$a"
        rowAt(other, "primary:dev/$a")

        val outcome = RecordingDeleter.deleteCopies(context, listOf(other))

        assertFalse(outcome.isComplete)
        assertTrue(outcome.survivors.single().let { it.unknown && !it.folderUnreadable })
        assertAllKept()
    }

    @Test
    fun `a deleted folder on another volume is never proven gone, even with a held grant`() = runBlocking {
        val sdTree = "content://$authority/tree/1234-5678:dev".toUri()
        context.contentResolver.takePersistableUriPermission(sdTree, rw)
        val sd = uri("1234-5678:dev", a)
        rowAt(sd, "1234-5678:dev/$a")
        TwoFoldersProvider.goneRoots += "1234-5678:dev"

        val outcome = RecordingDeleter.deleteCopies(context, listOf(sd))

        assertTrue("SD or OTG: folder-unreadable, kept", outcome.survivors.single().folderUnreadable)
        assertAllKept()
        context.contentResolver.releasePersistableUriPermission(sdTree, rw)
    }

    @Test
    fun `a folder listing that is still loading is unknown, not unreadable`() = runBlocking {
        deletedInFileManager()
        TwoFoldersProvider.loadingChildren += "primary:dev"

        val outcome = RecordingDeleter.deleteCopies(context, listOf(uri("primary:dev", a)))

        assertTrue(outcome.survivors.single().let { it.unknown && !it.folderUnreadable })
        assertAllKept()
    }

    @Test
    fun `a pinned this-phone-only delete of a file deleted in a file manager resolves and finishes`() = runBlocking {
        deletedInFileManager()

        val r = PinnedCopyResolver.resolve(context, a, RecordingDeleter.CopyKind.DEVICE, PinnedCopyResolver.CopyPin(uri("primary:dev", a).toString(), 100L))

        assertEquals(PinnedCopyResolver.Resolution.Resolved(uri("primary:dev", a)), r)
        assertTrue(RecordingDeleter.deleteCopies(context, listOf(uri("primary:dev", a))).isComplete)
        assertNull(dao.findByName(a))
    }

    @Test
    fun `refresh forgets a row in another readable folder only with both proofs`() = runBlocking {
        dao.deleteByName(a)
        dao.upsert(RecordingEntry(a, localUri = uri("primary:old", a).toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        TwoFoldersProvider.files += "primary:old/other.ogg" // the old folder lists, without the recording
        TwoFoldersProvider.missingFileIae += "primary:old/$a"
        val inDev = { u: String -> u.startsWith("content://$authority/tree/primary:dev/") }
        val catalog = RecordingCatalog.all(context)

        TwoFoldersProvider.failChildren["primary:old"] = { SecurityException("grant released") }
        assertTrue("an unreadable old folder forgets nothing", DeviceFolderRescan.goneElsewhere(context, catalog, inDev, 10_000_000L).gone.isEmpty())

        TwoFoldersProvider.failChildren.clear()
        val found = DeviceFolderRescan.goneElsewhere(context, catalog, inDev, 10_000_000L)

        assertEquals(setOf(uri("primary:old", a).toString()), found.gone)
        DeviceFolderRescan.forgetRows(context, catalog, found.gone)
        assertNull("the dead row is forgotten", dao.findByName(a))
    }

    @Test
    fun `refresh keeps a row in another folder when the file still answers`() = runBlocking {
        dao.deleteByName(a)
        dao.upsert(RecordingEntry(a, localUri = uri("primary:old", a).toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        TwoFoldersProvider.files += "primary:old/other.ogg"
        TwoFoldersProvider.failQuery += "primary:old/$a" // absent from the listing, but the document gives no answer
        val inDev = { u: String -> u.startsWith("content://$authority/tree/primary:dev/") }

        val found = DeviceFolderRescan.goneElsewhere(context, RecordingCatalog.all(context), inDev, 10_000_000L)

        assertTrue(found.gone.isEmpty())
        assertEquals(1, found.candidates)
    }
}
