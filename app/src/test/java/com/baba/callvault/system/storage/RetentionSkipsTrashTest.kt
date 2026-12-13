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
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.UntrackedRecordings
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #539 A3 through the real retention worker: a copy the trash holds is the trash's to empty, never retention's. A trashed Drive copy
 * has no catalog row and looks "untracked"; a partial trash (U9) keeps a row for the copy it could not take. An unreadable trash
 * (TrashedKeys.snapshotOrNull == null) deletes nothing this run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetentionSkipsTrashTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val old = 1_000L
    private val trashedName = "20240101_131010.000+0200_in_0504444444.ogg"
    private val trashedUri = Uri.parse("content://com.example.dev/tree/r/document/$trashedName")
    private val cataloguedName = "20240101_101010.000+0200_in_0501111111.ogg"
    private val cataloguedUri = "content://com.example.dev/tree/r/document/$cataloguedName"
    private lateinit var doc: DocumentFile

    @Before
    fun setUp(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        com.baba.callvault.data.recordings.RecordingCatalog.forgetUnconfirmedDriveSizesOnce(context)
        prefs.setRecordingFolderUri(null)
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setRetentionLocalDays(7)
        prefs.setStorageCapBytes(0L)
        dao.upsert(RecordingEntry(cataloguedName, localUri = cataloguedUri, localSizeBytes = 500L, lastModified = old, origin = RecordingOrigin.RECORDED))
        mockkObject(RecordingsRepository)
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } returns true
        val item = RecordingItem(trashedUri, trashedName, 500L, old, null, null, old, number = null)
        mockkObject(UntrackedRecordings)
        // As production gives it: a file with no row is listed as left alone, never as deletable.
        coEvery { UntrackedRecordings.find(any()) } returns UntrackedRecordings.Found(device = emptyList(), drive = emptyList(), leftAlone = listOf(item))
        doc = mockk()
        every { doc.delete() } returns true
        mockkStatic(DocumentFile::class)
        every { DocumentFile.fromSingleUri(any(), trashedUri) } returns doc
        mockkObject(TrashedKeys)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        prefs.setRetentionLocalDays(0)
    }

    private fun sweep() = runBlocking {
        assertEquals(ListenableWorker.Result.success(), TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork())
    }

    private fun catalogedDeletes() = runCatching {
        coVerify(atLeast = 1) { RecordingsRepository.deleteCopy(any(), Uri.parse(cataloguedUri), any()) }
    }.isSuccess

    @Test
    fun `an expired untracked copy the trash holds is not deleted by age`() {
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns TrashedKeys.Snapshot(setOf(trashedName), setOf(com.baba.callvault.data.recordings.RecordingDeleter.keyOf(trashedUri)))

        sweep()

        verify(exactly = 0) { doc.delete() }
        assertEquals("the library's own expired call still ages out", true, catalogedDeletes())
    }

    @Test
    fun `a trashed document is matched by its key even under another name`() {
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns TrashedKeys.Snapshot(emptySet(), setOf(com.baba.callvault.data.recordings.RecordingDeleter.keyOf(trashedUri)))

        sweep()

        verify(exactly = 0) { doc.delete() }
    }

    @Test
    fun `a catalogued copy of a call the trash holds in part is not deleted by age`() {
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns TrashedKeys.Snapshot(setOf(cataloguedName), emptySet())

        sweep()

        assertEquals(false, catalogedDeletes())
    }

    @Test
    fun `an unreadable trash deletes nothing this run`() {
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns null

        sweep()

        verify(exactly = 0) { doc.delete() }
        assertEquals(false, catalogedDeletes())
    }

    @Test
    fun `with nothing in the trash a file with no catalogue row is still never deleted by age`() {
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns TrashedKeys.Snapshot.EMPTY

        sweep()

        verify(exactly = 0) { doc.delete() }
    }

    // ---- round 2: a trash that lands after the run's start snapshot still wins, under the delete lock

    @Test
    fun `a copy trashed after the run started is not deleted, the re-check under the lock sees it`() {
        val held = TrashedKeys.Snapshot(setOf(trashedName, cataloguedName), setOf(com.baba.callvault.data.recordings.RecordingDeleter.keyOf(trashedUri)))
        coEvery { TrashedKeys.snapshotOrNull(any()) } returnsMany listOf(TrashedKeys.Snapshot.EMPTY, held)

        sweep()

        verify(exactly = 0) { doc.delete() }
        assertEquals(false, catalogedDeletes())
    }

    @Test
    fun `a trash that cannot be read at delete time deletes nothing`() {
        coEvery { TrashedKeys.snapshotOrNull(any()) } returnsMany listOf(TrashedKeys.Snapshot.EMPTY, null)

        sweep()

        verify(exactly = 0) { doc.delete() }
        assertEquals(false, catalogedDeletes())
    }

    // ---- the size cap and the trash (BabApps #157, M3): a trashed row is neither evicted nor replaced

    @Test
    fun `a trashed row the cap picks is neither evicted nor replaced by the next oldest`() {
        runBlocking {
            prefs.setRetentionLocalDays(0)
            prefs.setStorageCapBytes(1200L)
            // Four own recordings of 500 B over a 1200 B cap: the two oldest are picked. The oldest is in the trash.
            val oldestName = "20240101_090000.000+0200_in_0500000001.ogg"
            val thirdName = "20240103_101010.000+0200_in_0503333333.ogg"
            val newestName = "20240104_101010.000+0200_in_0504444444.ogg"
            fun own(name: String, at: Long) = RecordingEntry(name, localUri = "content://com.example.dev/tree/r/document/$name", localSizeBytes = 500L, lastModified = at, origin = RecordingOrigin.RECORDED)
            dao.upsert(own(oldestName, 100L))
            dao.upsert(own(thirdName, 3_000L))
            dao.upsert(own(newestName, 4_000L))
            coEvery { TrashedKeys.snapshotOrNull(any()) } returns TrashedKeys.Snapshot(setOf(oldestName), emptySet())
        }

        sweep()

        fun deleted(name: String) = runCatching {
            coVerify(atLeast = 1) { RecordingsRepository.deleteCopy(any(), Uri.parse("content://com.example.dev/tree/r/document/$name"), any()) }
        }.isSuccess
        assertEquals("the trashed row is the trash's, the cap leaves it", false, deleted("20240101_090000.000+0200_in_0500000001.ogg"))
        assertEquals("the second oldest goes: the cap needed it anyway", true, catalogedDeletes())
        assertEquals("the cap does not reach for a replacement for the refused row", false, deleted("20240103_101010.000+0200_in_0503333333.ogg"))
        assertEquals(false, deleted("20240104_101010.000+0200_in_0504444444.ogg"))
    }
}
