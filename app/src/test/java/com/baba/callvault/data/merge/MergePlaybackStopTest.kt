/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream

/**
 * BabApps #536 (review R2-M3): a merge or un-merge stops a playing recording right before the files it replaces are
 * deleted, awaited, and never for a merge that consumes nothing. The audio layer is stubbed, as in [MergeKeepsPartDataTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MergePlaybackStopTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private val partA = "20260901_143200.000+0300_out_5551234.m4a"
    private val partB = "20260901_144000.000+0300_in_5551234.m4a"
    private val folder = "content://com.android.externalstorage.documents/tree/primary%3ARec"
    private val dao get() = RecordingDatabase.get(context).recordingDao()

    private data class Call(val names: List<String>, val partAStillCatalogued: Boolean)

    private val calls = mutableListOf<Call>()
    private val logged = mutableListOf<String>()

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        val prefs = AppPreferences(context)
        prefs.setRecordingFolderUri(Uri.parse(folder))
        prefs.setKeepOriginalsAfterMerge(false)
        listOf(partA, partB).forEach { name ->
            val file = File(context.filesDir, name).apply { writeBytes(ByteArray(50)) }
            RecordingCatalog.recordLocal(context, name, Uri.fromFile(file), 50L, 1_000L, origin = RecordingOrigin.RECORDED)
        }
        mockkObject(SafHelper, AudioConcat, AudioSplit, MergeFormat, StorageRouter)
        every { SafHelper.createAudioFile(any(), any(), any(), any(), any()) } answers {
            val staging = File.createTempFile("merge", ".tmp", context.filesDir)
            val fd = ParcelFileDescriptor.open(staging, ParcelFileDescriptor.MODE_READ_WRITE)
            SafHelper.SafResult(uri = null, descriptor = fd, displayName = "Rec/x", stagingFile = staging)
        }
        every { AudioConcat.concat(any(), any(), any()) } answers {
            FileOutputStream(secondArg<FileDescriptor>()).write(ByteArray(100))
            listOf(
                AudioConcat.PartBoundary(0, 10, 0L, 1_000_000L, 0L, 0L),
                AudioConcat.PartBoundary(10, 10, 1_000_000L, 1_000_000L, 0L, 0L),
            )
        }
        every { AudioSplit.split(any(), any(), any(), any()) } answers {
            thirdArg<List<FileDescriptor>>().forEach { FileOutputStream(it).write(ByteArray(40)) }
        }
        every { MergeFormat.frameCount(any()) } returnsMany listOf(20, 10, 10)
        every { SafHelper.deleteDocument(any(), any()) } returns true
        justRun { StorageRouter.route(any(), any(), any(), any()) }
        every { SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val published = File(context.filesDir, "pub-" + thirdArg<String>())
            arg<File>(4).copyTo(published, overwrite = true)
            Uri.fromFile(published)
        }
        every { SafHelper.fileSize(any(), any()) } answers { File(secondArg<Uri>().path!!).length() }
        com.baba.callvault.utils.PlaybackLog.sink = { _, line: SafeLine -> logged += line.render() }
        PlaybackStopHook.listener = PlaybackStopHook.Listener { _, names ->
            calls += Call(names.toList(), dao.findByName(partA) != null)
        }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        PlaybackStopHook.listener = null
        unmockkAll()
        val parts = RecordingDatabase.get(context).mergePartDao()
        dao.getAll().forEach {
            parts.deleteParts(it.displayName)
            RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE)
        }
    }

    @Test
    fun a_merge_that_consumes_the_parts_stops_playback_first_and_names_them() = runBlocking {
        val outcome = MergeService.merge(context, partA, listOf(partB))
        assertTrue("$outcome", outcome is MergeService.Outcome.Merged)
        assertEquals(1, calls.size)
        assertEquals(listOf(partA, partB), calls[0].names)
        assertTrue("the hook ran before the part's row was retired", calls[0].partAStillCatalogued)
        assertEquals("then the part is gone", null, dao.findByName(partA))
    }

    @Test
    fun a_refused_merge_never_stops_playback() = runBlocking {
        val refused = MergeService.merge(context, partA, emptyList())
        assertTrue("$refused", refused is MergeService.Outcome.Refused)
        val duplicate = MergeService.merge(context, partA, listOf(partA))
        assertTrue("$duplicate", duplicate is MergeService.Outcome.Refused)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun a_merge_that_keeps_the_originals_never_stops_playback() = runBlocking {
        AppPreferences(context).setKeepOriginalsAfterMerge(true)
        val outcome = MergeService.merge(context, partA, listOf(partB))
        assertTrue("$outcome", outcome is MergeService.Outcome.Merged)
        assertTrue(calls.isEmpty())
        assertNotNull(dao.findByName(partA))
    }

    @Test
    fun a_throwing_hook_never_fails_a_verified_merge_and_is_logged_always_on() = runBlocking {
        PlaybackStopHook.listener = PlaybackStopHook.Listener { _, _ -> throw IllegalStateException("boom") }
        val outcome = MergeService.merge(context, partA, listOf(partB))
        assertTrue("$outcome", outcome is MergeService.Outcome.Merged)
        assertEquals(listOf("playback notice: MERGE_HOOK failed (IllegalStateException)"), logged)
    }

    @Test
    fun an_unmerge_stops_a_playing_merged_file_before_it_is_deleted() = runBlocking {
        val merged = (MergeService.merge(context, partA, listOf(partB)) as MergeService.Outcome.Merged).mergedName
        calls.clear()
        var mergedStillCatalogued = false
        PlaybackStopHook.listener = PlaybackStopHook.Listener { _, names ->
            calls += Call(names.toList(), false)
            mergedStillCatalogued = dao.findByName(merged) != null
        }
        val outcome = MergeService.unMerge(context, merged)
        assertEquals(MergeService.Outcome.UnMerged(2), outcome)
        assertEquals(listOf(merged), calls.single().names)
        assertTrue(mergedStillCatalogued)
        assertEquals(null, dao.findByName(merged))
    }
}
