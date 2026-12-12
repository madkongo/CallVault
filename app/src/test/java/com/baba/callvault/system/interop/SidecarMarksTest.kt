/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.system.interop.SidecarMarks.Mark
import com.baba.callvault.system.interop.TranscriptSidecar.SidecarApply
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/**
 * G11-A r2 (review M1, M2): with the sidecar setting off, a recording no `.md` can exist for costs no I/O (R43); the first
 * time is settled by a one-time check, never on the save path; and runs for one name are serialised, so a late refresh can
 * never write back text a delete removed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SidecarMarksTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val folder: Uri = Uri.parse("content://tree/marks")
    private val drive: Uri = Uri.parse("content://com.google.android.apps.docs.storage/tree/marks")
    private val name = "call_20261127_151515.000+0200_in.ogg"
    private val md = TranscriptSidecar.sidecarNameFor(name)
    private val files = FakeSidecarFiles()
    private val original = TranscriptSidecar.files
    private val originalSchedule = SidecarMarks.scheduleCheck
    private var checks = 0

    @Before
    fun setUp() = runBlocking {
        TranscriptSidecar.files = files
        SidecarMarks.scheduleCheck = { checks++ }
        context.getSharedPreferences("sidecar_marks", Context.MODE_PRIVATE).edit().clear().commit()
        AppPreferences(context).apply { setRecordingFolderUri(folder); setStorageTarget(StorageTarget.LOCAL); setDriveFolderUri(null) }
        RecordingCatalog.recordLocal(context, name, Uri.parse("content://local/$name"), 10L, 1L, origin = RecordingOrigin.RECORDED)
        RecordingExtrasRepository.saveNote(context, name, "a note")
        files.listings = 0
        checks = 0
        context.getSharedPreferences("sidecar_marks", Context.MODE_PRIVATE).edit().clear().commit()
        Unit
    }

    @After
    fun tearDown() = runBlocking {
        // A test WorkManager with a network-constrained request left waiting outlived this class in the JVM fork and broke a
        // later class's own WorkManager (DurationBudgetTest's enqueue, the 2026-11-27 gate): [workManagerRule] now cancels it and drops
        // it after every test.
        RecordingExtrasRepository.saveNote(context, name, "")
        RecordingCatalog.removeName(context, name, CascadeReason.USER_DELETE)
        TranscriptSidecar.files = original
        SidecarMarks.scheduleCheck = originalSchedule
        AppPreferences(context).setStorageTarget(StorageTarget.LOCAL)
    }

    private fun apply(on: Boolean = false) = runBlocking { TranscriptSidecar.applyFor(context, name, settingOn = on) }

    @Test
    fun `setting off and mark NONE - no listing at all`() = runBlocking {
        assertTrue(SidecarMarks.settle(context)) // positively listed: nothing there
        files.listings = 0
        assertEquals(Mark.NONE, SidecarMarks.markOf(context, md))
        assertEquals(SidecarApply.SKIPPED_BY_SETTING, apply())
        assertEquals(0, files.listings)
    }

    @Test
    fun `mark UNKNOWN - never lists on the save path, queues the one-time check and remembers the name`() = runBlocking {
        files.put(folder, md, "old deleted words")
        assertEquals(SidecarApply.STOOD_DOWN, apply())
        assertEquals(0, files.listings)
        assertEquals(1, checks)
        // The check lists once, finds the file, and hands back the skipped name to bring up to date.
        assertTrue(SidecarMarks.settle(context))
        assertEquals(listOf(name), SidecarMarks.skippedNames(context))
        assertEquals(Mark.MAY_EXIST, SidecarMarks.markOf(context, md))
        assertEquals(SidecarApply.WROTE, apply())
        assertFalse(files.textOf(folder, md)!!.contains("old deleted words"))
    }

    @Test
    fun `r5 - a check run that settles the mark while the to-do is written does not leave this save waiting for the next start`() = runBlocking {
        files.put(folder, md, "old deleted words")
        val original = TranscriptSidecar.afterTodoRecorded
        TranscriptSidecar.afterTodoRecorded = { assertTrue(runBlocking { SidecarMarks.settle(context) }) }
        try {
            assertNotEquals(SidecarApply.STOOD_DOWN, apply())
        } finally {
            TranscriptSidecar.afterTodoRecorded = original
        }
        assertEquals(Mark.MAY_EXIST, SidecarMarks.markOf(context, md))
        assertFalse(files.textOf(folder, md)!!.contains("old deleted words"))
    }

    @Test
    fun `a failed listing settles nothing - the mark stays UNKNOWN`() = runBlocking {
        files.unlistable += folder
        assertFalse(SidecarMarks.settle(context))
        assertEquals(Mark.UNKNOWN, SidecarMarks.markOf(context, md))
    }

    @Test
    fun `a Drive listing that fails settles nothing either`() = runBlocking {
        AppPreferences(context).apply { setDriveFolderUri(drive); setStorageTarget(StorageTarget.BOTH) }
        files.unlistable += drive
        assertFalse(SidecarMarks.settle(context))
        assertEquals(Mark.UNKNOWN, SidecarMarks.markOf(context, md))
    }

    @Test
    fun `a folder change reads as UNKNOWN`() = runBlocking {
        SidecarMarks.settle(context)
        assertEquals(Mark.NONE, SidecarMarks.markOf(context, md))
        AppPreferences(context).setRecordingFolderUri(Uri.parse("content://tree/other"))
        assertEquals(Mark.UNKNOWN, SidecarMarks.markOf(context, md))
        AppPreferences(context).setRecordingFolderUri(folder)
    }

    @Test
    fun `a written sidecar is marked before it exists, and a cleared one goes back to NONE`() = runBlocking {
        SidecarMarks.settle(context)
        assertEquals(SidecarApply.WROTE, apply(on = true))
        assertEquals(Mark.MAY_EXIST, SidecarMarks.markOf(context, md))
        RecordingExtrasRepository.writeNoteRow(context, name, "")
        assertEquals(SidecarApply.CLEARED, apply())
        assertEquals(Mark.NONE, SidecarMarks.markOf(context, md))
    }

    @Test
    fun `M2 - a refresh that read the text before a delete never writes it back after the delete's own run`() = runBlocking {
        SidecarMarks.settle(context)
        RecordingExtrasRepository.writeNoteRow(context, name, "secret words")
        apply(on = true) // a file with the words about to be deleted
        val firstListing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        var calls = 0
        TranscriptSidecar.files = object : SidecarFiles by files {
            override fun list(context: Context, folder: Uri): Map<String, Uri>? {
                if (calls++ == 0) { firstListing.complete(Unit); release.await() }
                return files.list(context, folder)
            }
        }
        val late = async(kotlinx.coroutines.Dispatchers.IO) { TranscriptSidecar.applyFor(context, name, settingOn = true) }
        firstListing.await() // the first run holds the name and has read the text
        RecordingExtrasRepository.writeNoteRow(context, name, "kept part") // the delete commits: the secret words are gone
        val deleteRun = async(kotlinx.coroutines.Dispatchers.IO) { TranscriptSidecar.applyFor(context, name, settingOn = true) }
        // Give the delete's run the chance to finish first (it can only without the per-name lock). A wait budget, not an
        // assertion: on a slow machine the race is merely not provoked, which can never fail correct code.
        kotlinx.coroutines.withTimeoutOrNull(RACE_BUDGET_MS) { deleteRun.await() }
        release.countDown()
        late.await(); deleteRun.await()
        assertFalse("the deleted text must not survive in the .md", files.textOf(folder, md)!!.contains("secret words"))
        assertTrue(calls >= 2)
    }

    // ---- r3: the to-do hand-off, the settle race, our own renames ----

    private fun runWorker(attempt: Int = 0) = runBlocking {
        androidx.work.testing.TestListenableWorkerBuilder<SidecarMarkCheckWorker>(context).setRunAttemptCount(attempt).build().doWork()
    }

    @Test
    fun `r3 - a text delete on UNKNOWN plus a failing check keeps the to-do, and the retry cleans the md and its Drive copy`() = runBlocking {
        AppPreferences(context).apply { setDriveFolderUri(drive); setStorageTarget(StorageTarget.BOTH) }
        files.put(folder, md, "deleted words")
        files.put(drive, md, "deleted words")
        RecordingExtrasRepository.writeNoteRow(context, name, "") // the text delete commits
        assertEquals(SidecarApply.STOOD_DOWN, apply()) // UNKNOWN: a to-do, no I/O
        assertEquals(listOf(name), SidecarMarks.skippedNames(context))
        assertTrue(SidecarMarks.settle(context)) // the folders were listed once; the files are there: MAY_EXIST
        files.unlistable += drive // then Drive goes offline before the to-do runs
        assertEquals(androidx.work.ListenableWorker.Result.retry(), runWorker())
        assertEquals("the to-do stays", listOf(name), SidecarMarks.skippedNames(context))
        files.unlistable -= drive
        assertEquals(androidx.work.ListenableWorker.Result.success(), runWorker(attempt = 1))
        assertEquals(emptyList<String>(), SidecarMarks.skippedNames(context))
        assertNull(files.textOf(folder, md))
        assertNull(files.textOf(drive, md))
    }

    @Test
    fun `r4 - ten offline runs keep the to-do, never fail, never give up`() {
        apply()
        files.unlistable += folder
        repeat(10) { attempt -> assertEquals(androidx.work.ListenableWorker.Result.retry(), runWorker(attempt)) }
        assertEquals(listOf(name), SidecarMarks.skippedNames(context))
    }

    @Test
    fun `r4 - every app start re-enqueues the check (KEEP) while a to-do exists, and not without one`() {
        val enqueued = ArrayList<androidx.work.ExistingWorkPolicy>()
        val original = SidecarMarks.enqueueCheck
        SidecarMarks.enqueueCheck = { _, policy -> enqueued += policy }
        try {
            SidecarMarks.scheduleIfOwed(context)
            assertEquals(emptyList<androidx.work.ExistingWorkPolicy>(), enqueued)
            apply() // a to-do
            SidecarMarks.scheduleIfOwed(context)
            SidecarMarks.scheduleIfOwed(context) // a second start in the same boot still queues it
            assertEquals(listOf(androidx.work.ExistingWorkPolicy.KEEP, androidx.work.ExistingWorkPolicy.KEEP), enqueued)
        } finally {
            SidecarMarks.enqueueCheck = original
        }
    }

    @Test
    fun `r4 R3-M1 - a folder change during the run is a stand-down - the to-do stays and is done on the next run`() = runBlocking {
        files.put(folder, md, "deleted words")
        RecordingExtrasRepository.writeNoteRow(context, name, "")
        apply()
        assertTrue(SidecarMarks.settle(context))
        val other = Uri.parse("content://tree/elsewhere")
        var changed = false
        TranscriptSidecar.files = object : SidecarFiles by files {
            override fun list(context: Context, folder: Uri): Map<String, Uri>? {
                if (!changed) { changed = true; AppPreferences(context).setRecordingFolderUri(other) } // the user picks a new folder
                return files.list(context, folder)
            }
        }
        assertEquals(androidx.work.ListenableWorker.Result.retry(), runWorker())
        assertEquals("a stand-down is never done", listOf(name), SidecarMarks.skippedNames(context))
        AppPreferences(context).setRecordingFolderUri(folder)
        TranscriptSidecar.files = files
        assertEquals(androidx.work.ListenableWorker.Result.success(), runWorker(attempt = 1))
        assertEquals(emptyList<String>(), SidecarMarks.skippedNames(context))
        assertNull(files.textOf(folder, md))
    }

    @Test
    fun `r4 - a to-do noted during the run is not cleared by it, and is run again before the worker finishes`() = runBlocking {
        apply()
        assertTrue(SidecarMarks.settle(context))
        var runs = 0
        var renoted = false
        TranscriptSidecar.files = object : SidecarFiles by files {
            override fun list(context: Context, folder: Uri): Map<String, Uri>? {
                runs++
                if (!renoted) { renoted = true; SidecarMarks.noteSkipped(context, name) } // a newer skip while this run works
                return files.list(context, folder)
            }
        }
        files.put(folder, md, "an older file") // a file exists, so every run lists and rewrites it
        SidecarMarks.markMayExist(context, md)
        assertEquals(androidx.work.ListenableWorker.Result.success(), runWorker())
        assertTrue("the newer to-do got its own run", runs >= 2)
        assertEquals(emptyList<String>(), SidecarMarks.skippedNames(context))
    }

    @Test
    fun `r3 - markMayExist before the first settle keeps the owed to-dos`() {
        apply() // UNKNOWN: a to-do
        assertTrue(SidecarMarks.markMayExist(context, "other.md"))
        assertEquals(listOf(name), SidecarMarks.skippedNames(context))
    }

    @Test
    fun `r3 - a mark set while the check lists the folders is never wiped`() = runBlocking {
        TranscriptSidecar.files = object : SidecarFiles by files {
            override fun list(context: Context, folder: Uri): Map<String, Uri>? {
                SidecarMarks.markMayExist(context, md) // a write lands while the listing runs
                return files.list(context, folder)
            }
        }
        assertTrue(SidecarMarks.settle(context))
        assertEquals(Mark.MAY_EXIST, SidecarMarks.markOf(context, md))
    }

    @Test
    fun `r3 - the rescan marks any md it finds`() = runBlocking {
        assertTrue(SidecarMarks.settle(context))
        assertTrue(SidecarMarks.markFound(context, listOf("copied-by-hand.md")))
        assertEquals(Mark.MAY_EXIST, SidecarMarks.markOf(context, "copied-by-hand.md"))
    }

    // ---- r5 ----

    @Test
    fun `r5 R4-M1 - a failing to-do is told once per stamp - retries do not repeat it, a new to-do tells again`() = runBlocking {
        val told = ArrayList<Int>()
        val original = SidecarMarkCheckWorker.teller
        SidecarMarkCheckWorker.teller = { _, text -> told += text }
        try {
            files.put(folder, md, "deleted words")
            RecordingExtrasRepository.writeNoteRow(context, name, "")
            apply() // a to-do
            assertTrue(SidecarMarks.settle(context))
            files.refuseDelete = true // the clean-up keeps failing
            runWorker(); runWorker(attempt = 1)
            assertEquals(listOf(com.baba.callvault.R.string.library_text_file_kept), told)
            SidecarMarks.noteSkipped(context, name) // a new to-do for the same name: a new stamp
            runWorker(attempt = 2)
            assertEquals(2, told.size)
        } finally {
            SidecarMarkCheckWorker.teller = original
        }
    }

    private fun initWork() {
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
    }

    private fun checkWork() = androidx.work.WorkManager.getInstance(context)
        .getWorkInfosForUniqueWork(SidecarMarkCheckWorker.WORK_NAME).get()

    @Test
    fun `r5 - fifty unsettled saves during a lasting failure queue one check, not a chain`() = runBlocking {
        initWork()
        SidecarMarks.scheduleCheck = originalSchedule
        AppPreferences(context).apply { setDriveFolderUri(drive); setStorageTarget(StorageTarget.BOTH) } // CONNECTED: it waits
        repeat(50) { apply() }
        val infos = checkWork()
        assertEquals(1, infos.count { !it.state.isFinished })
    }

    @Test
    fun `r5 - the request needs a network when Drive is in use, and not when local only`() = runBlocking {
        initWork()
        AppPreferences(context).apply { setDriveFolderUri(drive); setStorageTarget(StorageTarget.BOTH) }
        SidecarMarks.enqueueCheck(context, androidx.work.ExistingWorkPolicy.REPLACE)
        assertEquals(androidx.work.NetworkType.CONNECTED, checkWork().single().constraints.requiredNetworkType)
        androidx.work.WorkManager.getInstance(context).cancelUniqueWork(SidecarMarkCheckWorker.WORK_NAME).result.get()
        AppPreferences(context).apply { setDriveFolderUri(null); setStorageTarget(StorageTarget.LOCAL) }
        files.unlistable += folder // the run (no constraint, so it runs at once) retries and stays visible
        SidecarMarks.enqueueCheck(context, androidx.work.ExistingWorkPolicy.REPLACE)
        val local = checkWork().first { it.state != androidx.work.WorkInfo.State.CANCELLED }
        assertEquals(androidx.work.NetworkType.NOT_REQUIRED, local.constraints.requiredNetworkType)
    }

    private companion object {
        const val RACE_BUDGET_MS = 5_000L
    }
}
