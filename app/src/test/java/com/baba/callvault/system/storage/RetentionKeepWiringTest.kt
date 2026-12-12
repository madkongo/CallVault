/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.data.userdata.UserBlock
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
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
 * BabApps #431 section 4 through the real sweep: what the clean-up deletes once its protection is one rule
 * ([DurableKeep]). The storage folder is an in-memory fake; the database, catalog and worker are the real ones.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetentionKeepWiringTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val folder = "content://fake.docs/tree/primary%3ARec"
    private lateinit var io: FakeSidecarFolderIo
    private val deleted = mutableListOf<String>()

    private val plain = "20240101_101010.000+0200_in_0501111111.ogg"
    private val dbStarred = "20240102_101010.000+0200_in_0502222222.ogg"
    private val sidecarStarred = "20240103_101010.000+0200_in_0503333333.ogg"
    private val renamed = "20240104_101010.000+0200_in_0504444444.ogg"
    private val torn = "20240105_101010.000+0200_in_0505555555.ogg"
    private val all = listOf(plain, dbStarred, sidecarStarred, renamed, torn)

    private fun local(name: String) = "$folder/document/$name"

    @Before
    fun setUp(): Unit = runBlocking {
        io = FakeSidecarFolderIo()
        DurableKeep.ioFactory = { io }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        prefs.setRecordingFolderUri(Uri.parse(folder))
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setFileNameTemplate(AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE)
        prefs.setRetentionDriveDays(0)
        prefs.setRetentionLocalDays(7)
        prefs.setStorageCapBytes(0L)
        val print = FileFingerprint(size = 4096L, modifiedMs = 1L, hash = "feedface")
        all.forEach { n ->
            dao.upsert(
                RecordingEntry(
                    n, localUri = local(n), localSizeBytes = if (n == renamed) 4096L else 500L, lastModified = 1_000L,
                    fingerprint = if (n == renamed) print.encode() else null,
                    origin = RecordingOrigin.RECORDED,
                )
            )
            io.put(folder, n, "audio")
        }
        FavouriteRepository.add(context, dbStarred)
        // starred only in its sidecar (the database lost it: a reinstall)
        io.put(folder, sidecarStarred.substringBeforeLast('.') + ".json", UserBlockFormat.write(null, UserBlock(null, true, emptyList(), 1, 0L)))
        // starred under an OLD name, whose bytes are now this file: found by content key
        io.put(folder, "old-name.json", UserBlockFormat.write(null, UserBlock(print.contentKey(), true, emptyList(), 1, 0L)))
        io.put(folder, torn.substringBeforeLast('.') + ".json", """{"callvault":{"user":{"star""")
        mockkObject(RecordingsRepository)
        mockkObject(RecordingSidecars)
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } answers {
            deleted += secondArg<Uri>().toString().substringAfterLast('/'); true
        }
        coEvery { RecordingSidecars.deleteOrphanedFor(any(), any()) } returns 0
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        DurableKeep.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        all.forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        prefs.setRetentionLocalDays(0)
    }

    private fun sweep() = runBlocking { TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork() }

    @Test
    fun `the sweep deletes only the call nothing protects`() {
        sweep()

        assertEquals("the database star, the sidecar-only star, the renamed starred file and the unreadable sidecar's file all stay", listOf(plain), deleted)
    }

    @Test
    fun `a folder whose sidecars cannot be listed gets no deletes at all`() {
        io.failList = true

        sweep()

        assertEquals(emptyList<String>(), deleted)
    }

    @Test
    fun `the size cap protects the same files`() = runBlocking {
        prefs.setRetentionLocalDays(0)
        prefs.setStorageCapBytes(1L) // everything is over the cap

        sweep()

        assertEquals(listOf(plain), deleted)
    }
}
