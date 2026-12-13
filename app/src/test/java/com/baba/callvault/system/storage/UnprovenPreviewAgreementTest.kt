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
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.coVerify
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
 * BabApps #157 round 4: the review's second step and the sweep answer the same question with the same planner. What the step says the
 * next clean-up removes after "These are mine" is what a real sweep then removes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnprovenPreviewAgreementTest {
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val stranger = "audio_2024-03-05_14-22-10.ogg"
    private val own1 = "20240101_101010.000+0200_in_0501111111.ogg"
    private val own2 = "20240102_101010.000+0200_in_0502222222.ogg"

    private fun local(name: String) = "content://com.example.dev/tree/r/document/$name"

    private fun row(name: String, at: Long, origin: RecordingOrigin) =
        RecordingEntry(name, localUri = local(name), localSizeBytes = 500L, lastModified = at, origin = origin)

    @Before
    fun setUp(): Unit = runBlocking {
        prefs.setRecordingFolderUri(null)
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setRetentionLocalDays(0)
        prefs.setRetentionDriveDays(0)
        prefs.setStorageCapBytes(0L)
        mockkObject(RecordingsRepository)
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } returns true
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        prefs.setRetentionLocalDays(0)
        prefs.setStorageCapBytes(0L)
    }

    private fun sweep() = runBlocking {
        assertEquals(ListenableWorker.Result.success(), TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork())
    }

    private fun deletedNames(): Set<String> = mockkCalls()

    private fun mockkCalls(): Set<String> = listOf(stranger, own1, own2).filter { n ->
        runCatching { coVerify(atLeast = 1) { RecordingsRepository.deleteCopy(any(), Uri.parse(local(n)), any()) } }.isSuccess
    }.toSet()

    private fun seed(vararg rows: RecordingEntry) = runBlocking { rows.forEach { dao.upsert(it) } }

    private fun previewAll(): UnprovenReview.Preview = runBlocking {
        UnprovenReview.preview(context, UnprovenReview.list(context)!!)!!
    }

    @Test
    fun `device-only with a cap, the step says an own recording goes for good, and the sweep then removes exactly that`() {
        seed(row(own1, 10L, RecordingOrigin.RECORDED), row(own2, 20L, RecordingOrigin.RECORDED), row(stranger, 30L, RecordingOrigin.FOUND))
        prefs.setStorageCapBytes(1000L)
        sweep()
        assertEquals("before marking: the stranger's bytes are not counted, nothing goes", emptySet<String>(), deletedNames())

        val preview = previewAll()
        assertEquals(UnprovenReview.Preview(ticked = 1, phoneCopiesOnly = 0, permanent = 1), preview)
        runBlocking { UnprovenReview.confirm(context, UnprovenReview.list(context)!!) }
        sweep()

        assertEquals("the sweep removes what the step announced: the oldest own recording", setOf(own1), deletedNames())
    }

    @Test
    fun `with age retention, marking an expired file is announced and then done`() {
        seed(row(stranger, 1L, RecordingOrigin.FOUND))
        prefs.setRetentionLocalDays(30)

        val preview = previewAll()
        runBlocking { UnprovenReview.confirm(context, UnprovenReview.list(context)!!) }
        sweep()

        assertEquals(UnprovenReview.Preview(ticked = 1, phoneCopiesOnly = 0, permanent = 1), preview)
        assertEquals(setOf(stranger), deletedNames())
    }

    @Test
    fun `a young file with retention only says nothing will be deleted, and the sweep keeps it`() {
        seed(row(stranger, System.currentTimeMillis(), RecordingOrigin.FOUND))
        prefs.setRetentionLocalDays(30)

        assertEquals(UnprovenReview.Preview(1, 0, 0), previewAll())
        runBlocking { UnprovenReview.confirm(context, UnprovenReview.list(context)!!) }
        sweep()

        assertEquals(emptySet<String>(), deletedNames())
    }

    @Test
    fun `a starred marked file is not counted, and the sweep keeps it`() {
        seed(row(stranger, 1L, RecordingOrigin.FOUND))
        runBlocking { FavouriteRepository.add(context, stranger) }
        prefs.setRetentionLocalDays(30)

        assertEquals(UnprovenReview.Preview(1, 0, 0), previewAll())
        runBlocking { UnprovenReview.confirm(context, UnprovenReview.list(context)!!) }
        sweep()

        assertEquals(emptySet<String>(), deletedNames())
    }
}
