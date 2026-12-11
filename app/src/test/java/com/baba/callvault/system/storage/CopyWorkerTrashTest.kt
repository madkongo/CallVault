/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #539 F7 and A5 through the real after-call copy worker (only the copier process is stubbed): an upload that lands for a call the
 * user moved to the trash while it ran never puts the call back in the library (no markDrive) and never takes its phone copy; the landed
 * document is added to the trash entry. An unreadable trash stamps nothing and deletes nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CopyWorkerTrashTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261210_101010.000+0200_in_0501111111.ogg"
    private val src = Uri.parse("content://com.example.dev/tree/r/document/$name")
    private val driveCopy = Uri.parse("content://com.google.android.apps.docs.storage/tree/d/document/$name")
    private val size = 500L
    private val mtime = 1_700_000_000_000L
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val trashDao get() = TranscriptDatabase.get(context).trashDao()

    private fun entry(driveUri: String? = null) = TrashEntry(
        displayName = name, kind = TrashKind.RECORDING, state = TrashState.IN_TRASH, hidesName = true, trashedAt = 1L, keepDays = 30,
        localPlacement = LocalPlacement.MARKED, origLocalUri = src.toString(), localParentUri = null, trashLocalUri = null,
        localSize = size, localModified = 1L, driveUri = driveUri, driveSize = null, driveModified = null, sidecarUris = "",
        catalogJson = null, label = null, appKey = null, durationMs = null, bytes = size, lastTryAt = 0L,
    )

    @Before
    fun setUp(): Unit = runBlocking {
        mockkObject(SafHelper)
        every { SafHelper.fileSize(any(), src) } returns size
        mockkConstructor(DriveCopyClient::class)
        justRun { anyConstructed<DriveCopyClient>().close() }
        coEvery { anyConstructed<DriveCopyClient>().call(any(), any(), any()) } returns
            DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(SafHelper.CopyResult.Copied(driveCopy, size), CopyTimings(), size, name, driveMtime = mtime))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        dao.deleteByName(name)
    }

    private fun runCopy(fileName: String = name, deleteLocal: Boolean = true, isSidecar: Boolean = false) = runBlocking {
        TestListenableWorkerBuilder<RecordingCopyWorker>(context)
            .setInputData(
                workDataOf(
                    RecordingCopyWorker.KEY_SRC to src.toString(),
                    RecordingCopyWorker.KEY_DEST_FOLDER to "content://com.google.android.apps.docs.storage/tree/d",
                    RecordingCopyWorker.KEY_NAME to fileName,
                    RecordingCopyWorker.KEY_DELETE_LOCAL to deleteLocal,
                    RecordingCopyWorker.KEY_IS_SIDECAR to isSidecar,
                )
            ).build().doWork()
    }

    @Test
    fun `an upload that lands for a trashed call is added to its trash entry and the call stays out of the library`() = runBlocking {
        trashDao.put(entry())

        runCopy()

        assertNull("markDrive would have put the call back", dao.findByName(name))
        val held = trashDao.find(name, TrashKind.RECORDING, 1L)!!
        assertEquals(driveCopy.toString(), held.driveUri)
        assertEquals("Drive's own size and time, for part A's identity check", size, held.driveSize)
        assertEquals(mtime, held.driveModified)
        verify(exactly = 0) { SafHelper.deleteDocument(any(), any()) }
    }

    @Test
    fun `an entry that already holds a Drive document keeps it`() = runBlocking {
        trashDao.put(entry(driveUri = "content://com.google.android.apps.docs.storage/tree/d/document/older"))

        runCopy()

        assertNull(dao.findByName(name))
        assertEquals("content://com.google.android.apps.docs.storage/tree/d/document/older", trashDao.find(name, TrashKind.RECORDING, 1L)!!.driveUri)
    }

    @Test
    fun `an unreadable trash stamps nothing and takes no phone copy`() = runBlocking {
        mockkObject(TrashedKeys)
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns null

        runCopy()

        assertNull(dao.findByName(name))
        verify(exactly = 0) { SafHelper.deleteDocument(any(), any()) }
    }

    @Test
    fun `a call that is not in the trash is stamped as before`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, src, size, 1_000L, origin = RecordingOrigin.RECORDED)

        runCopy(deleteLocal = false)

        assertEquals(driveCopy.toString(), dao.findByName(name)!!.driveUri)
    }

    @Test
    fun `the details file of a trashed call is left where it is`() = runBlocking {
        trashDao.put(entry())
        val sidecar = name.substringBeforeLast('.') + ".json"

        runCopy(fileName = sidecar, isSidecar = true)

        verify(exactly = 0) { SafHelper.deleteDocument(any(), any()) }
        assertNotNull(trashDao.find(name, TrashKind.RECORDING, 1L))
        assertNull(dao.findByName(sidecar))
    }
}
