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
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.merge.MergeGuard
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.data.userdata.UserBlock
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #690 D16, D24, D27: the clean-up keeps a call in a collection, says why it kept what it kept, and re-reads the marks at the delete. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CollectionRetentionTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val tdb get() = TranscriptDatabase.get(context)
    private val folder = "content://fake.docs/tree/primary%3ARec"
    private lateinit var io: FakeSidecarFolderIo
    private val deleted = mutableListOf<String>()
    private val byStar = "20240101_101010.000+0200_in_0501111111.ogg"
    private val byTag = "20240102_101010.000+0200_in_0502222222.ogg"
    private val bySidecar = "20240103_101010.000+0200_in_0503333333.ogg"
    private val plain = "20240104_101010.000+0200_in_0504444444.ogg"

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
        mockkObject(RecordingsRepository, RecordingSidecars)
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } answers {
            deleted += Uri.decode(secondArg<Uri>().toString().substringAfterLast('/')); true
        }
        coEvery { RecordingSidecars.deleteOrphanedFor(any(), any()) } returns 0
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        DurableKeep.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        listOf(byStar, byTag, bySidecar, plain).forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        prefs.setRetentionLocalDays(0)
        prefs.setRecordingFolderUri(null)
    }

    private suspend fun oldCall(n: String) {
        dao.upsert(RecordingEntry(n, localUri = "$folder/document/$n", localSizeBytes = 500L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        io.put(folder, n, "audio")
    }

    private fun sweep() = runBlocking { TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork() }

    @Test
    fun `a call in a collection is kept like a starred one, and the kept copies are counted by reason`() = runBlocking {
        listOf(byStar, byTag, bySidecar, plain).forEach { oldCall(it) }
        tdb.favouriteDao().add(byStar)
        tdb.tagDao().add(RecordingTagEntry(byTag, "Work"))
        // Only the file beside it says it is in a collection (a reinstall lost the database row).
        io.put(folder, bySidecar.substringBeforeLast('.') + ".json", UserBlockFormat.write(null, UserBlock(null, false, listOf("Work"), 1, 0L)))

        sweep()

        assertEquals("only the unmarked call goes", listOf(plain), deleted)
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("kept 1 cop(ies) for a star, 1 for a collection only, 1 for a sidecar"))
    }

    @Test
    fun `a tag added after the run built its keep still wins at the delete, and is counted`() = runBlocking {
        oldCall(plain)
        mockkObject(MergeGuard)
        // Asked inside the delete lock right before the delete: the user adds the call to a collection at that moment.
        coEvery { MergeGuard.refuse(any(), any(), any(), any()) } answers {
            runBlocking { tdb.tagDao().add(RecordingTagEntry(plain, "Work")) }
            false
        }

        sweep()

        assertEquals(emptyList<String>(), deleted)
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("kept 1 cop(ies) marked after this run started"))
    }

    @Test
    fun `a mark that cannot be re-read at the delete keeps the copy, and is counted`() = runBlocking {
        oldCall(plain)
        tdb.tagDao().allTags() // the transcripts database exists, so the re-read is attempted
        mockkObject(MergeGuard, TranscriptDatabase.Companion)
        var failNext = false
        every { TranscriptDatabase.get(any()) } answers {
            if (failNext) { failNext = false; throw IllegalStateException("disk") } else callOriginal()
        }
        // Asked inside the delete lock right before the mark re-read: the next database read fails.
        coEvery { MergeGuard.refuse(any(), any(), any(), any()) } answers { failNext = true; false }

        sweep()

        assertEquals(emptyList<String>(), deleted)
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("kept 1 cop(ies) marked after this run started"))
    }

    @Test
    fun `the clean-up's cascade keeps a tag-only call's tags, note and transcript`() = runBlocking {
        listOf(byTag, plain).forEach { n ->
            tdb.noteDao().upsertNote(RecordingNoteEntry(n, "note"))
        }
        tdb.tagDao().add(RecordingTagEntry(byTag, "Work"))

        TranscriptCascade.deleteFor(context, listOf(byTag, plain), CascadeReason.RETENTION_DELETE)

        assertNotNull("a collected call's note survives", tdb.noteDao().note(byTag))
        assertEquals(listOf("Work"), tdb.tagDao().tagsFor(byTag))
        assertNull("an unmarked call's note goes", tdb.noteDao().note(plain))
    }

    @Test
    fun `the clean-up texts say calls in a collection are never deleted`() {
        listOf(R.string.retention_description, R.string.storage_cap_caption, R.string.storage_cap_confirm_message, R.string.unstar_body_unknown, R.string.unstar_body_ask)
            .forEach { id -> assertTrue(context.resources.getResourceEntryName(id), context.resources.getString(id).contains("calls in a collection")) }
    }
}
