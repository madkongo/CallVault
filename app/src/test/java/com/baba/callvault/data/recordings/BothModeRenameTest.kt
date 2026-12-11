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
import com.baba.callvault.data.recordings.DeviceFolderRescan.Listed
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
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
 * N2-003 (BabApps #431): a call renamed in the device folder while a Drive copy exists. The re-linked row used to drop the
 * Drive reference, stranding the old-name Drive copy (untracked, then aged out by retention while the sweep uploaded a second
 * copy under the new name). Now the Drive document is renamed with it; when that fails the row keeps the old reference,
 * flagged, so the copy stays tracked and starred, and the next upload settles it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BothModeRenameTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val authority = "both.mode.rename"
    private val from = "20240101_101010.000+0200_in_0501111111.ogg"
    private val to = "renamed-20240101_101010.000+0200_in_0501111111.ogg"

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
        // The user renamed the device file in a file manager: dev/from is gone, dev/to is there; Drive still has the old name.
        TwoFoldersProvider.files += listOf("dev/$to", "drive/$from")
        dao.upsert(RecordingEntry(from, localUri = uri("dev", from).toString(), driveUri = uri("drive", from).toString(), localSizeBytes = 100L, driveSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        TranscriptDatabase.get(context).noteDao().upsertNote(RecordingNoteEntry(from, "note", 1L))
        mockkObject(StorageRouter)
        justRun { StorageRouter.route(any(), any(), any(), any()) }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        listOf(from, to).forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    private fun rename() = RenameMatcher.Rename(
        RenameMatcher.Gone(from, uri("dev", from).toString(), 100L, 1_000L, null),
        Listed(to, uri("dev", to).toString(), 100L, 1_000L),
    )

    @Test
    fun `the Drive copy is renamed with the call and the row keeps tracking it`() = runBlocking {
        val result = DeviceFolderRescan.applyRename(context, rename())

        assertEquals(DeviceFolderRescan.RenameResult.RELINKED, result)
        val row = dao.findByName(to)!!
        assertEquals(uri("drive", to).toString(), row.driveUri)
        assertEquals(100L, row.driveSizeBytes)
        assertFalse(row.driveNameStale)
        assertTrue("drive/$to" in TwoFoldersProvider.files)
        assertFalse("the old name is not left behind", "drive/$from" in TwoFoldersProvider.files)
        assertNull(dao.findByName(from))
        verify(exactly = 0) { StorageRouter.route(any(), any(), any(), any()) }
    }

    @Test
    fun `the Drive copy's details file follows the rename too`() = runBlocking {
        TwoFoldersProvider.files += listOf("dev/${from.substringBeforeLast('.')}.json", "drive/${from.substringBeforeLast('.')}.json")

        DeviceFolderRescan.applyRename(context, rename())

        assertTrue("drive/${to.substringBeforeLast('.')}.json" in TwoFoldersProvider.files)
        assertFalse("drive/${from.substringBeforeLast('.')}.json" in TwoFoldersProvider.files)
    }

    @Test
    fun `when Drive refuses the rename the new row keeps the OLD Drive copy, flagged, and one upload is queued`() = runBlocking {
        TwoFoldersProvider.refuseRename += "drive/$from"

        val result = DeviceFolderRescan.applyRename(context, rename())

        assertEquals(DeviceFolderRescan.RenameResult.RELINKED, result)
        val row = dao.findByName(to)!!
        assertEquals("the old copy stays tracked, so it stays starred and is not an untracked file", uri("drive", from).toString(), row.driveUri)
        assertTrue(row.driveNameStale)
        assertTrue("drive/$from" in TwoFoldersProvider.files)
        verify(exactly = 1) { StorageRouter.route(any(), any(), eq(to), any()) }
    }

    @Test
    fun `a Drive copy whose size no longer matches is not renamed on a guess`() = runBlocking {
        dao.upsert(dao.findByName(from)!!.copy(driveSizeBytes = 999L))

        DeviceFolderRescan.applyRename(context, rename())

        val row = dao.findByName(to)!!
        assertTrue(row.driveNameStale)
        assertTrue("drive/$from" in TwoFoldersProvider.files)
        assertFalse("drive/$to" in TwoFoldersProvider.files)
    }

    @Test
    fun `a new name that already has its own Drive copy keeps that one and touches the old copy not at all`() = runBlocking {
        TwoFoldersProvider.files += "drive/$to"
        dao.upsert(RecordingEntry(to, driveUri = uri("drive", to).toString(), driveSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))

        DeviceFolderRescan.applyRename(context, rename())

        val row = dao.findByName(to)!!
        assertEquals(uri("drive", to).toString(), row.driveUri)
        assertFalse(row.driveNameStale)
        assertTrue("the old copy was not renamed over it", "drive/$from" in TwoFoldersProvider.files)
    }

    @Test
    fun `the upload of the new name settles a stale copy - the old one goes only once the new one is proven`() = runBlocking {
        TwoFoldersProvider.refuseRename += "drive/$from"
        DeviceFolderRescan.applyRename(context, rename())
        TwoFoldersProvider.files += "drive/$to" // the sweep uploaded the new name

        RecordingCatalog.markDrive(context, to, uri("drive", to), driveSizeBytes = 55L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        assertTrue("size not proven against the device copy: the stale one stays", "drive/$from" in TwoFoldersProvider.files)

        RecordingCatalog.markDrive(context, to, uri("drive", to), driveSizeBytes = 100L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)

        val row = dao.findByName(to)!!
        assertFalse(row.driveNameStale)
        assertEquals(uri("drive", to).toString(), row.driveUri)
        assertFalse("proven: the old-name copy is removed", "drive/$from" in TwoFoldersProvider.files)
        assertNotNull(TranscriptDatabase.get(context).noteDao().note(to))
    }
}
