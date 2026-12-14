/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.merge

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream

/**
 * A real in-memory-Room merge/un-merge environment for the BabApps #431 data-integrity tests: the audio layer is stubbed
 * (as in [MergeKeepsPartDataTest]) so that [MergeService.merge] and [MergeService.unMerge] run end to end over the real
 * catalog and the real transcripts database. Every merge joins two inputs of 1 s each.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
abstract class MergeHarness {

    /** Inherited by every subclass: the catalog and transcripts databases are emptied before and closed after each test (#470). */
    @get:Rule
    val isolatedDb = IsolatedDbRule()

    protected lateinit var context: Context
    protected val partA = "20260901_143200.000+0300_out_5551234.m4a"
    protected val partB = "20260901_144000.000+0300_in_5551234.m4a"
    protected val partC = "20260901_150000.000+0300_in_5551234.m4a"
    protected val folder = "content://com.android.externalstorage.documents/tree/primary%3ARec"

    protected val dao get() = RecordingDatabase.get(context).recordingDao()
    protected val tdb get() = TranscriptDatabase.get(context)

    @Before
    fun harnessSetUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        val prefs = AppPreferences(context)
        prefs.setRecordingFolderUri(Uri.parse(folder))
        listOf(partA, partB, partC).forEach { name ->
            val file = File(context.filesDir, name).apply { writeBytes(ByteArray(50)) }
            RecordingCatalog.recordLocal(context, name, Uri.fromFile(file), 50L, 1_000L, origin = RecordingOrigin.RECORDED)
        }
        TestHolds.reset()
        com.baba.callvault.system.updates.UpdateCallGate.readerOverride = {
            com.baba.callvault.system.updates.UpdateCallGate.Verdict.FREE
        }
        prefs.setStorageTarget(com.baba.callvault.data.StorageTarget.LOCAL)
        mockkObject(SafHelper, AudioConcat, AudioSplit, MergeFormat, StorageRouter,
            com.baba.callvault.system.updates.UpdateCallGate)
        every { com.baba.callvault.system.updates.UpdateCallGate.callFree(any(), any()) } returns true
        every { SafHelper.listFolder(any(), any(), any()) } answers {
            SafHelper.FolderListing((listOf(partA, partB, partC).map { File(context.filesDir, it) } + published)
                .filter { it.exists() }.map { SafHelper.FolderListing.Entry(it.name, Uri.fromFile(it), it.length(), 1L, "audio/mp4") })
        }
        // Five bytes per encoded sample. Count from the actual open file, including chained joins.
        every { MergeFormat.frameCount(any()) } answers { frames(firstArg()) }
        every { AudioConcat.concat(any(), any(), any()) } answers {
            var start = 0
            firstArg<List<FileDescriptor>>().map { fd ->
                val count = frames(fd)
                FileOutputStream(secondArg<FileDescriptor>()).write(ByteArray(count * 5) { 7 })
                AudioConcat.PartBoundary(start, count, start * 100_000L, count * 100_000L, 0, 0)
                    .also { start += count }
            }
        }
        every { AudioSplit.split(any(), any(), any(), any()) } answers {
            thirdArg<List<FileDescriptor>>().zip(secondArg<List<AudioSplit.Cut>>()).forEach { (fd, cut) ->
                FileOutputStream(fd).write(ByteArray(cut.frameCount * 5) { 7 })
            }
        }
        every { SafHelper.deleteDocument(any(), any()) } answers { deletes++; false }
        every { StorageRouter.routeCopy(any(),any(),any(),any(),false,true) } returns true
        every { SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val dest = File(output, thirdArg<String>())
            beforePublish(dest)
            arg<File>(4).copyTo(dest)
            published.add(dest)
            afterPublish(dest)
            publishedUri(dest)
        }
    }

    protected val output by lazy { File(context.filesDir, "published").apply { mkdirs() } }
    protected val published = mutableListOf<File>()
    protected var beforePublish: (File) -> Unit = {}
    protected var afterPublish: (File) -> Unit = {}
    protected var publishedUri: (File) -> Uri = { Uri.fromFile(it) }
    protected var deletes = 0
    protected val manifests get() = RecordingDatabase.get(context).mergePartDao()
    protected fun frames(fd: FileDescriptor) = (java.io.FileInputStream(fd).channel.size() / 5).toInt()

    @After
    fun harnessTearDown(): Unit = runBlocking {
        MergeIO.limitForTest = null
        TestHolds.reset()
        PlaybackStopHook.listener = null
        unmockkAll()
        com.baba.callvault.system.updates.UpdateCallGate.resetForTest()
        AppPreferences(context).setDriveFolderUri(null)
        val parts = RecordingDatabase.get(context).mergePartDao()
        dao.getAll().forEach {
            parts.deleteParts(it.displayName)
            RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE)
        }
        listOf(partA, partB, partC).forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE) }
        // These tests share one database with the rest of the suite: leave no star, tag or ledger row behind for another class.
        tdb.favouriteDao().allFavourites().forEach { tdb.favouriteDao().deleteFor(it) }
        tdb.tagDao().allTags().forEach { tdb.tagDao().deleteEverywhere(it) }
        tdb.userSyncDao().all().forEach { tdb.userSyncDao().deleteFor(it.displayName) }
    }

    /** One transcript with a single segment of [text] at 0..900 ms. */
    protected suspend fun transcribe(name: String, text: String) {
        tdb.transcriptDao().upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, "model", "en", 1L, null))
        tdb.transcriptDao().replaceSegments(name, listOf(TranscriptSegmentEntry(0, name, 0, 900, text, null)))
    }

    protected suspend fun note(name: String, text: String) = tdb.noteDao().upsertNote(RecordingNoteEntry(name, text))

    protected suspend fun merge(primary: String, vararg then: String): String {
        val outcome = MergeService.merge(context, primary, then.toList())
        assertTrue("$outcome", outcome is MergeService.Outcome.Merged)
        return (outcome as MergeService.Outcome.Merged).mergedName
    }
}
