/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.TranscribeAgainBackup
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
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

/**
 * G10 §11 Small (F) `RunnerDriveOnlyLineTest` (§7.5 "Now", #216): a run that reaches a recording with nothing on the phone
 * says WHY in the always-on log, with debug logging off: only in Drive, or gone. An unreadable catalog is unknown: the run
 * waits (resumable), it is never told "gone" and a redo's kept row is not put back. Through the real runner and catalog.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RunnerDriveOnlyLineTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = QueueTestKit.reset(context, rows = listOf(NAME), catalogued = listOf(NAME))

    @After
    fun tearDown() = QueueTestKit.reset(context, rows = listOf(NAME), catalogued = listOf(NAME))

    private fun runner() = TranscriptionRunner(context) { _, _, _, _, _, _, _ -> error("must not decode") }

    private suspend fun run(runner: TranscriptionRunner = runner(), kind: RunKind = RunKind.TAP) =
        runner.runOne("small-q5_1", "/models/small.bin", "en", NAME, request = RunRequest(kind)) to runner

    @Test
    fun `an unattended run on a Drive-only recording is skipped with the Drive-only line (G10-F2, only a tap downloads)`() = runBlocking {
        RecordingCatalog.markDrive(context, NAME, "content://drive/$NAME".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        RenameForwarding.catalogContains = { _, _ -> true }

        val (stored, runner) = run(kind = RunKind.AFTER_CALL)

        assertFalse(stored)
        assertFalse("a Drive-only skip is not a resumable stop", runner.systemStopped)
        val timeline = QueueTestKit.timeline(context)
        assertTrue("no Drive-only line in: $timeline", timeline.contains(RunnerSkipLines.DRIVE_ONLY))
        assertFalse(timeline.contains(RunnerSkipLines.GONE))
        assertFalse("the always-on line carries the file name", timeline.contains("in_drive"))
    }

    @Test
    fun `a tap on a Drive-only recording whose download fails ends FAILED with the download cause and is announced (G10-F r2 G-M3, G10-F2)`() = runBlocking {
        RecordingCatalog.markDrive(context, NAME, "content://drive/$NAME".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        RenameForwarding.catalogContains = { _, _ -> true }
        val told = mutableListOf<TranscriptNotice.Outcome>()
        val runner = TranscriptionRunner(context, onFinished = { _, outcome -> told += outcome }) { _, _, _, _, _, _, _ -> error("must not decode") }

        assertFalse(runner.runOne("small-q5_1", "/models/small.bin", "en", NAME, request = RunRequest(RunKind.TAP)))

        val row = TranscriptDatabase.get(context).transcriptDao().findTranscript(NAME)
        assertEquals("a tap on a Drive-only call failed silently", TranscriptState.FAILED, row?.state)
        assertEquals(RunnerSkipLines.FAILED_DRIVE_DOWNLOAD, row?.errorMessage)
        assertEquals(listOf(TranscriptNotice.Outcome.Failed), told)
    }

    @Test
    fun `a Drive-only tap whose FAILED write fails is still announced (G10-F r3 L4)`() = runBlocking {
        RecordingCatalog.markDrive(context, NAME, "content://drive/$NAME".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        RenameForwarding.catalogContains = { _, _ -> true }
        val told = mutableListOf<TranscriptNotice.Outcome>()
        val runner = TranscriptionRunner(context, onFinished = { _, outcome -> told += outcome }) { _, _, _, _, _, _, _ -> error("must not decode") }
        runner.driveDownloadMark = { _, _, _ -> throw IllegalStateException("disk I/O error") }

        assertFalse(runner.runOne("small-q5_1", "/models/small.bin", "en", NAME, request = RunRequest(RunKind.TAP)))

        assertEquals("the tap was not told", listOf(TranscriptNotice.Outcome.Failed), told)
    }

    @Test
    fun `a Drive-only redo whose restore write fails is still announced, as not restored (r4 L)`() = runBlocking {
        RecordingCatalog.markDrive(context, NAME, "content://drive/$NAME".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        RenameForwarding.catalogContains = { _, _ -> true }
        val told = mutableListOf<TranscriptNotice.Outcome>()
        val runner = TranscriptionRunner(context, onFinished = { _, outcome -> told += outcome }) { _, _, _, _, _, _, _ -> error("must not decode") }
        runner.restoreBackup = { throw IllegalStateException("disk I/O error") }

        assertFalse(runner.runOne("small-q5_1", "/models/small.bin", "en", NAME, request = RunRequest(RunKind.TAP)))

        assertEquals(listOf(TranscriptNotice.Outcome.FailedPreviousNotRestored), told)
    }

    @Test
    fun `an unattended run on a Drive-only recording only skips, and writes no failure`() = runBlocking {
        RecordingCatalog.markDrive(context, NAME, "content://drive/$NAME".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        RenameForwarding.catalogContains = { _, _ -> true }

        assertFalse(runner().runOne("small-q5_1", "/models/small.bin", "en", NAME, request = RunRequest(RunKind.AFTER_CALL)))

        assertNull(TranscriptDatabase.get(context).transcriptDao().findTranscript(NAME))
        assertTrue(QueueTestKit.timeline(context).contains(RunnerSkipLines.DRIVE_ONLY))
    }

    @Test
    fun `a Transcribe again tap on a Drive-only recording keeps the old transcript and says so`() = runBlocking {
        RecordingCatalog.markDrive(context, NAME, "content://drive/$NAME".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        RenameForwarding.catalogContains = { _, _ -> true }
        val dao = TranscriptDatabase.get(context).transcriptDao()
        dao.upsertTranscript(TranscriptEntry(displayName = NAME, state = TranscriptState.DONE, updatedAt = 5L))
        TranscribeAgainBackup.save(context, dao.findTranscript(NAME)!!)
        dao.upsertTranscript(TranscriptEntry(displayName = NAME, state = TranscriptState.QUEUED, updatedAt = 6L))
        val told = mutableListOf<TranscriptNotice.Outcome>()
        val runner = TranscriptionRunner(context, onFinished = { _, outcome -> told += outcome }) { _, _, _, _, _, _, _ -> error("must not decode") }

        runner.runOne("small-q5_1", "/models/small.bin", "en", NAME, request = RunRequest(RunKind.TAP))

        assertEquals(TranscriptState.DONE, dao.findTranscript(NAME)?.state)
        assertEquals(listOf(TranscriptNotice.Outcome.FailedPreviousKept), told)
    }

    @Test
    fun `a recording that is gone is skipped with the gone line`() = runBlocking {
        RenameForwarding.catalogContains = { _, _ -> true }

        val (stored, runner) = run()

        assertFalse(stored)
        assertFalse(runner.systemStopped)
        val timeline = QueueTestKit.timeline(context)
        assertTrue("no gone line in: $timeline", timeline.contains(RunnerSkipLines.GONE))
        assertFalse(timeline.contains(RunnerSkipLines.DRIVE_ONLY))
    }

    @Test
    fun `an unreadable catalog waits, never says gone, and keeps the redo's backup`() = runBlocking {
        RenameForwarding.catalogContains = { _, _ -> true }
        val dao = TranscriptDatabase.get(context).transcriptDao()
        dao.upsertTranscript(TranscriptEntry(displayName = NAME, state = TranscriptState.DONE, updatedAt = 5L))
        TranscribeAgainBackup.save(context, dao.findTranscript(NAME)!!)
        dao.upsertTranscript(TranscriptEntry(displayName = NAME, state = TranscriptState.QUEUED, updatedAt = 6L))
        val runner = runner().apply { catalogRow = { Result.failure(IllegalStateException("db closed")) } }

        val (stored, _) = run(runner)

        assertFalse(stored)
        assertTrue("an unread catalog was not a resumable stop", runner.systemStopped)
        assertEquals(TranscriptionDeferrals.Cause.CATALOG_UNREAD, runner.deferCause)
        val timeline = QueueTestKit.timeline(context)
        assertTrue("no unread line in: $timeline", timeline.contains(RunnerSkipLines.CATALOG_UNREAD))
        assertFalse("unknown was told as gone", timeline.contains(RunnerSkipLines.GONE))
        assertNotNull("the redo's backup was restored on an unknown", TranscribeAgainBackup.peek(context, NAME))
        assertEquals(TranscriptState.QUEUED, dao.findTranscript(NAME)?.state)
        TranscribeAgainBackup.clear(context, NAME)
        assertNull(TranscribeAgainBackup.peek(context, NAME))
    }

    private companion object {
        const val NAME = "20261120_101500_in_drive.ogg"
    }
}
