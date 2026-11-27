/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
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
        RecordingCatalog.recordLocal(context, name, Uri.parse("content://local/$name"), 10L, 1L)
        RecordingExtrasRepository.saveNote(context, name, "a note")
        files.listings = 0
        checks = 0
        context.getSharedPreferences("sidecar_marks", Context.MODE_PRIVATE).edit().clear().commit()
        Unit
    }

    @After
    fun tearDown() = runBlocking {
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
        assertEquals(SidecarApply.SKIPPED_BY_SETTING, apply())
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
        assertEquals(SidecarApply.SKIPPED_BY_SETTING, apply()) // UNKNOWN: a to-do, no I/O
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
    fun `r3 - the check gives up after five runs for this boot, never success, and keeps the to-do`() {
        apply()
        files.unlistable += folder
        assertEquals(androidx.work.ListenableWorker.Result.failure(), runWorker(attempt = SidecarMarkCheckWorker.MAX_ATTEMPTS - 1))
        assertEquals(listOf(name), SidecarMarks.skippedNames(context))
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

    private companion object {
        const val RACE_BUDGET_MS = 5_000L
    }
}
