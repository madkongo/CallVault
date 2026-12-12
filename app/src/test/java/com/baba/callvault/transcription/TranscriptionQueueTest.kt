/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import android.content.Context
import androidx.core.net.toUri
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which recordings a scheduled run should pick up.
 *
 * Getting this wrong is expensive in a way the user feels: each recording costs roughly its own
 * duration in CPU, so a queue that re-offers finished or hopeless work burns a night of battery for
 * nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35]) // Robolectric 4.14 max; project targets SDK 36
class TranscriptionQueueTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun clearCatalog() = runBlocking {
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
    }

    @Test
    fun offers_a_recording_that_has_never_been_transcribed() = runBlocking {
        // Arrange
        catalogued("fresh.ogg", lastModified = 100L)

        // Act
        val pending = TranscriptionQueue.pending(context)

        // Assert
        assertEquals(listOf("fresh.ogg"), pending)
    }

    @Test
    fun excludes_a_recording_that_already_has_a_transcript() = runBlocking {
        // Arrange
        catalogued("done.ogg", lastModified = 100L)
        state("done.ogg", TranscriptState.DONE)

        // Act / Assert
        assertTrue(TranscriptionQueue.pending(context).isEmpty())
    }

    @Test
    fun excludes_a_recording_whose_last_attempt_failed() = runBlocking {
        // A permanently undecodable file would otherwise be retried on every scheduled run forever,
        // and the battery would pay for it nightly. Only an explicit tap retries a failure.
        catalogued("broken.ogg", lastModified = 100L)
        state("broken.ogg", TranscriptState.FAILED)

        assertTrue(TranscriptionQueue.pending(context).isEmpty())
    }

    @Test
    fun excludes_a_recording_that_is_already_running() = runBlocking {
        catalogued("busy.ogg", lastModified = 100L)
        state("busy.ogg", TranscriptState.RUNNING)

        assertTrue(TranscriptionQueue.pending(context).isEmpty())
    }

    @Test
    fun still_offers_a_recording_left_queued_by_an_interrupted_run() = runBlocking {
        // A job killed after marking work QUEUED must not strand it forever.
        catalogued("queued.ogg", lastModified = 100L)
        state("queued.ogg", TranscriptState.QUEUED)

        assertEquals(listOf("queued.ogg"), TranscriptionQueue.pending(context))
    }

    @Test
    fun skips_a_recording_with_no_local_copy() = runBlocking {
        // A Drive-only recording has no local file to decode, so queuing it guarantees a failure and
        // would then mark it FAILED, hiding it from a later run made after it syncs back down.
        val name = "drive-only.ogg"
        val local = "content://local/only".toUri()
        RecordingCatalog.recordLocal(context, name, local, 10L, 100L, origin = RecordingOrigin.RECORDED)
        RecordingCatalog.markDrive(context, name, "content://drive/only".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        RecordingCatalog.removeCopyByUri(context, local, CascadeReason.USER_DELETE)

        assertFalse(TranscriptionQueue.pending(context).contains(name))
    }

    @Test
    fun returns_oldest_first_so_a_backlog_drains_in_call_order() = runBlocking {
        // Arrange — catalogued out of order on purpose.
        catalogued("newest.ogg", lastModified = 300L)
        catalogued("oldest.ogg", lastModified = 100L)
        catalogued("middle.ogg", lastModified = 200L)

        // Act
        val pending = TranscriptionQueue.pending(context)

        // Assert
        assertEquals(listOf("oldest.ogg", "middle.ogg", "newest.ogg"), pending)
    }

    @Test
    fun honours_the_limit() = runBlocking {
        catalogued("a.ogg", lastModified = 100L)
        catalogued("b.ogg", lastModified = 200L)

        assertEquals(listOf("a.ogg"), TranscriptionQueue.pending(context, limit = 1))
    }

    @Test
    fun a_limit_of_zero_takes_the_whole_backlog() = runBlocking {
        // The user-facing "No limit" option. Zero must mean everything, not nothing — the opposite
        // reading would silently transcribe none of the backlog every night.
        catalogued("a.ogg", lastModified = 100L)
        catalogued("b.ogg", lastModified = 200L)

        assertEquals(
            listOf("a.ogg", "b.ogg"),
            TranscriptionQueue.pending(context, limit = TranscriptionQueue.NO_LIMIT)
        )
    }

    @Test
    fun offers_a_long_recording_like_any_other() = runBlocking {
        // There is no length limit any more: a three-hour call waits in the queue like a short one.
        catalogued("marathon.ogg", lastModified = 100L)
        catalogued("short.ogg", lastModified = 200L)

        assertEquals(listOf("marathon.ogg", "short.ogg"), TranscriptionQueue.pending(context))
    }

    @Test
    fun excludes_a_recording_waiting_for_a_keep_or_delete_answer() = runBlocking {
        // Transcribing a call the user may be about to delete spends its battery for nothing; Keep queues it.
        catalogued("held.ogg", lastModified = 100L)
        catalogued("kept.ogg", lastModified = 200L)
        AfterCallDecisions.hold(context, "held.ogg", "content://local/held.ogg".toUri(), "audio/ogg", isVoip = false)
        try {
            assertEquals(listOf("kept.ogg"), TranscriptionQueue.pending(context))
        } finally {
            AfterCallDecisions.release(context, "held.ogg")
        }
    }

    // -- releaseStaleWork (C95) --

    private fun startTestWorkManager() = workManagerRule.start(
        Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
    )

    @Test
    fun a_stale_running_row_with_no_work_behind_it_is_still_released() = runBlocking {
        startTestWorkManager()
        state("stale.ogg", TranscriptState.RUNNING)

        val released = TranscriptionQueue.releaseStaleWork(context)

        assertTrue(released >= 1)
        assertEquals(null, TranscriptDatabase.get(context).transcriptDao().findTranscript("stale.ogg"))
    }

    @Test
    fun rows_of_a_run_that_is_still_waiting_in_workmanager_are_left_alone() = runBlocking {
        // After a kill, WorkManager restarts the persisted run in the same process that is cleaning up: restoring or
        // deleting its rows then threw away a "transcribe again" that was about to finish (C95).
        startTestWorkManager()
        TranscriptionScheduler.runNow(context, "live.ogg", requiresCharging = true, userRequested = true)
        state("live.ogg", TranscriptState.QUEUED)

        val released = TranscriptionQueue.releaseStaleWork(context)

        assertEquals(0, released)
        assertEquals(TranscriptState.QUEUED, TranscriptDatabase.get(context).transcriptDao().findTranscript("live.ogg")!!.state)
    }

    @Test
    fun the_daily_sweep_waiting_for_tonight_does_not_hold_stale_rows_back() = runBlocking {
        // The periodic sweep is ENQUEUED almost all the time; counting it would make the cleanup never run.
        startTestWorkManager()
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        TranscriptionScheduler.apply(context)
        state("stale2.ogg", TranscriptState.RUNNING)

        TranscriptionQueue.releaseStaleWork(context)
        assertEquals(null, TranscriptDatabase.get(context).transcriptDao().findTranscript("stale2.ogg"))
    }

    private suspend fun catalogued(name: String, lastModified: Long) {
        RecordingCatalog.recordLocal(context, name, "content://local/$name".toUri(), 10L, lastModified, origin = RecordingOrigin.RECORDED)
    }

    private suspend fun state(name: String, state: TranscriptState) {
        TranscriptDatabase.get(context).transcriptDao()
            .upsertTranscript(TranscriptEntry(displayName = name, state = state))
    }
}
