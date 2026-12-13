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
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDao
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.userdata.UserDataCarrier
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * How an un-merge ends, said truthfully (BabApps #582, review round 3): the merged call is re-read when it is retired, a refused delete
 * or a row that stayed is told and never called "done", the staging folders of dead runs are swept at app start (never one a journal
 * still needs), and the always-on log carries what only the debug log carried before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnMergeRetireTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private val merged = "20260901_143200.001+0300_out_5551234.m4a"
    private val partA = "20260901_143200.000+0300_out_5551234.m4a"
    private val partB = "20260901_144000.000+0300_in_5551234.m4a"
    private val folder = "content://com.android.externalstorage.documents/tree/primary%3ARec"
    private val driveCopy = "content://com.google.android.apps.docs.storage/tree/d/document/$merged"
    private val lines = CopyOnWriteArrayList<String>()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val parts get() = RecordingDatabase.get(context).mergePartDao()
    private val workRoot get() = File(context.filesDir, "unmerge")

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        AppPreferences(context).setRecordingFolderUri(Uri.parse(folder))
        val file = File(context.filesDir, merged).apply { writeBytes(ByteArray(80)) }
        RecordingCatalog.recordLocal(context, merged, Uri.fromFile(file), 80L, 1_000L, origin = RecordingOrigin.RECORDED)
        parts.insertAll(
            listOf(
                MergePartEntry(merged, 1, partA, 0, 10, 0L, 1_000_000L, 1L, 0L, 0L),
                MergePartEntry(merged, 2, partB, 10, 10, 1_000_000L, 1_000_000L, 2L, 0L, 0L),
            )
        )
        mockkObject(SafHelper, AudioSplit, MergeFormat, StorageRouter, CallEndLog)
        every { AudioSplit.split(any(), any(), any(), any()) } answers {
            thirdArg<List<FileDescriptor>>().forEach { FileOutputStream(it).write(ByteArray(40)) }
        }
        every { MergeFormat.frameCount(any()) } returns 10
        every { SafHelper.deleteDocument(any(), any()) } returns true
        every { SafHelper.fileSize(any(), any()) } returns 40L
        every { SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val out = File(context.filesDir, "pub-" + thirdArg<String>())
            arg<File>(4).copyTo(out, overwrite = true)
            Uri.fromFile(out)
        }
        justRun { StorageRouter.route(any(), any(), any(), any()) }
        every { CallEndLog.record(any(), any()) } answers { lines += secondArg<SafeLine>().render() }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        TestHolds.reset()
        parts.deleteParts(merged)
        listOf(merged, partA, partB).forEach { dao.deleteByName(it) }
    }

    // ---- fix 3: the merged call is read again when it is retired ----

    @Test
    fun `a Drive copy that appeared after the run began is removed with the merged call, not left behind`() = runBlocking {
        mockkObject(UserDataCarrier)
        coEvery { UserDataCarrier.carry(any(), any(), any(), any(), any()) } coAnswers {
            // sync stamped a Drive copy while the parts were being published
            dao.upsert(dao.findByName(merged)!!.copy(driveUri = driveCopy, driveSizeBytes = 80L))
            true
        }

        MergeService.unMerge(context, merged)

        verify(exactly = 2) { SafHelper.deleteDocument(any(), merged) }
        assertNull(dao.findByName(merged))
    }

    // ---- L6: a refused delete or a row that stayed is not "done" ----

    @Test
    fun `a refused delete of the merged file is told always-on, and DONE is not logged for a partial retirement`() = runBlocking {
        every { SafHelper.deleteDocument(any(), merged) } returns false

        val outcome = MergeService.unMerge(context, merged)

        assertEquals(MergeService.Outcome.UnMerged(2), outcome)
        assertTrue("$lines", lines.any { it.contains("merged call's") && it.contains("not removed") })
        assertFalse("$lines", lines.any { it.contains("the merged call removed") })
        assertTrue("a distinct word for the partial end: $lines", lines.any { it.contains("only partly") })
        assertFalse(lines.any { it.contains(merged) })
    }

    @Test
    fun `a merged row that stays after its delete keeps the manifest and the journal, is told, and is not reported as done`() = runBlocking {
        mockkObject(RecordingCatalog)
        coEvery { RecordingCatalog.removeName(any(), merged, any()) } returns Unit // the row delete failed inside removeName and was swallowed

        val outcome = MergeService.unMerge(context, merged)

        assertEquals(MergeFailure.UNMERGE_UNFINISHED, (outcome as MergeService.Outcome.Failed).failure)
        assertNotNull(dao.findByName(merged))
        assertEquals("the manifest stays so a re-run can finish", 2, parts.partsOf(merged).size)
        assertEquals(listOf(merged), UnMergeRun.pendingNames(context.filesDir))
        assertTrue("$lines", lines.any { it.contains("row") && it.contains("kept") })
        assertFalse("$lines", lines.any { it.contains("the merged call removed") })
    }

    @Test
    fun `a clean retirement still logs DONE`() = runBlocking {
        MergeService.unMerge(context, merged)

        assertTrue("$lines", lines.any { it.contains("the merged call removed") })
        assertFalse(lines.any { it.contains("only partly") })
    }

    @Test
    fun `rows that could not be put back after a failed un-merge are told always-on`() = runBlocking {
        val failing = mockk<RecordingDao>()
        coEvery { failing.deleteByName(any()) } throws java.io.IOException("disk full")
        val before = listOf<Pair<String, RecordingEntry?>>(partA to null)

        val allBack = UnMergeRows.undoRows(context, before, failing)

        assertFalse(allBack)
        assertTrue("$lines", lines.any { it.contains("could not be put back") })
        assertFalse("no name in the line: $lines", lines.any { it.contains(partA) || it.contains("disk full") })
    }

    // ---- L2: staging folders of dead runs ----

    @Test
    fun startupPreservesShortCutJoinAndDownloadAfterSourceLoss() = runBlocking<Unit> {
        io.mockk.unmockkObject(SafHelper)
        val cut = File(workRoot, "dead-run").apply { mkdirs() }.resolve(partA)
        val stage = File(context.filesDir, "merge_stage_dead.tmp")
        val download = File(context.cacheDir, "merge-temp").apply { mkdirs() }.resolve("old-download")
        val interrupted = listOf(cut, stage, download)
        val audio = byteArrayOf(7, 4, 2)
        interrupted.forEach { it.writeBytes(audio); it.setLastModified(1L) }
        assertTrue(File(context.filesDir, merged).delete())
        com.baba.callvault.ui.common.UnMergeResume.sweepLeftovers(context)
        com.baba.callvault.system.storage.StaleTempSweep.run(context.filesDir, download.parentFile, System.currentTimeMillis())
        interrupted.forEach { assertTrue(it.name, it.isFile && audio.contentEquals(it.readBytes())) }
    }

    @Test
    fun startupLeavesLiveAndDeadCutsAlone() = runBlocking<Unit> {
        val liveName = "20260902_090000.001+0300_out_1.m4a"
        val claim = TestHolds.hold(context, listOf(liveName))
        val held = RunClaim.Held(RunJournal.find(context.filesDir, RunJournal.Kind.UNMERGE, liveName)!!, claim, takeover = false)
        val live = UnMergeRun.begin(context.filesDir, held)
        File(workRoot, "dead-no-journal").apply { mkdirs() }.resolve("x").writeBytes(ByteArray(3))
        File(workRoot, "dead-with-journal").apply { mkdirs() }.resolve("cut").writeBytes(ByteArray(3))

        val removed = UnMergeRun.sweepLeftovers(context.filesDir)

        assertEquals(0, removed)
        assertTrue(File(workRoot, "dead-no-journal/x").readBytes().contentEquals(ByteArray(3)))
        assertTrue(File(workRoot, "dead-with-journal/cut").readBytes().contentEquals(ByteArray(3)))
        assertTrue("a live run's folder is never swept", live.folder.exists())
        UnMergeRun.end(live)
        TestHolds.release(context, claim)
    }
}
