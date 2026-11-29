/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Review C46 (a rescued recording must reach Drive and transcription like any other), R17 (the rescue job is not
 * queued on every app start) and N37 (the job logs the standby bucket it ran in).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CutOffRescueWorkerTest {

    @get:Rule val tmp = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext<Application>()

    @After fun restoreSeam() {
        CutOffRescueWorker.stepsFor = CutOffRescueWorker.defaultStepsFor
    }

    // ---- C46 ----

    @Test
    fun a_rescued_recording_gets_the_drive_copy_and_transcription_hand_offs() {
        val calls = mutableListOf<List<Any>>()
        CutOffRescueWorker.stepsFor = { RescueTestSteps(onRoute = { name, uri, mime -> calls += listOf(name, uri, mime) }) }
        val uri = Uri.parse("content://x/tree/doc/20260928_cut.ogg")

        runBlocking {
            CutOffRescueWorker.afterPublished(context, "20260928_cut.ogg", uri, "audio/ogg", 1234L, 1_790_000_000_000L, 1_790_000_100_000L)
        }

        assertEquals(listOf(listOf<Any>("20260928_cut.ogg", uri, "audio/ogg")), calls)
    }

    @Test
    fun a_failing_hand_off_does_not_undo_the_save() {
        CutOffRescueWorker.stepsFor = { RescueTestSteps(onRoute = { _, _, _ -> error("drive folder gone") }) }
        val uri = Uri.parse("content://x/tree/doc/a.ogg")

        // Must not throw: the recording is already in the library; the hand-off is retried by the sweeps.
        runBlocking { CutOffRescueWorker.afterPublished(context, "a.ogg", uri, "audio/ogg", 10L, null, 5L) }
    }

    @Test
    fun a_call_saved_in_full_is_not_reported_as_cut_off_on_the_status_card() {
        CutOffRescueWorker.stepsFor = { ctx -> RescueTestSteps(health = SavedCallSteps.PhoneSteps(ctx)) }
        val uri = Uri.parse("content://x/tree/doc/full.ogg")

        runBlocking { CutOffRescueWorker.afterPublished(context, "full.ogg", uri, "audio/ogg", 10L, 1_000L, 5_000L, completeCall = true) }

        assertEquals(null, com.baba.callvault.data.health.SetupHealthStore(context).read().lastFailureReason)
    }

    // ---- R17 ----

    @Test
    fun nothing_is_queued_at_start_when_there_is_no_staging_folder() {
        assertFalse(CutOffRescueWorker.hasStagedWork(null))
    }

    @Test
    fun nothing_is_queued_at_start_when_the_staging_folder_is_empty() {
        assertFalse(CutOffRescueWorker.hasStagedWork(tmp.newFolder("staging")))
    }

    @Test
    fun a_staged_recording_is_queued_at_start() {
        val dir = tmp.newFolder("staging")
        File(dir, "rec_stage_123.tmp").writeText("audio")
        assertTrue(CutOffRescueWorker.hasStagedWork(dir))
    }

    @Test
    fun a_leftover_note_is_queued_at_start_so_it_still_gets_cleaned() {
        val dir = tmp.newFolder("staging")
        File(dir, "rec_stage_123.tmp" + StagingNote.SUFFIX).writeText("v=1")
        assertTrue(CutOffRescueWorker.hasStagedWork(dir))
    }

    @Test
    fun a_fresh_merge_temp_is_not_a_reason_to_queue() {
        val dir = tmp.newFolder("staging")
        File(dir, "merge_stage_9.tmp").writeText("x")
        assertFalse(CutOffRescueWorker.hasStagedWork(dir))
    }

    @Test
    fun a_day_old_merge_temp_is_queued_at_start_so_it_gets_removed() {
        val dir = tmp.newFolder("staging")
        File(dir, "merge_stage_9.tmp").writeText("x")
        val later = System.currentTimeMillis() + StaleTempSweep.MAX_AGE_MS + 1_000
        assertTrue(CutOffRescueWorker.hasStagedWork(dir, null, later))
    }

    // ---- N37 ----

    @Test
    fun the_standby_bucket_is_named_for_the_log() {
        assertEquals("EXEMPTED", CutOffRescueWorker.standbyBucketName(5).render())
        assertEquals("ACTIVE", CutOffRescueWorker.standbyBucketName(10).render())
        assertEquals(com.baba.callvault.services.recording.SettleTrigger.RESCUE_CHECK, CutOffRescueWorker.settleTrigger(callEndCheck = false))
        assertEquals(com.baba.callvault.services.recording.SettleTrigger.CALL_END_CHECK, CutOffRescueWorker.settleTrigger(callEndCheck = true))
        assertEquals(20_000L, CutOffRescueWorker.CALL_END_CHECK_DELAY_MS)
        assertEquals("WORKING_SET", CutOffRescueWorker.standbyBucketName(20).render())
        assertEquals("FREQUENT", CutOffRescueWorker.standbyBucketName(30).render())
        assertEquals("RARE", CutOffRescueWorker.standbyBucketName(40).render())
        assertEquals("RESTRICTED", CutOffRescueWorker.standbyBucketName(45).render())
        assertEquals("NEVER", CutOffRescueWorker.standbyBucketName(50).render())
        assertEquals("unknown(99)", CutOffRescueWorker.standbyBucketName(99).render())
    }
}

/** BabApps item 104: a cut-off caused by CallVault's own crash is worded as one, with the saved length, through the real rescue path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CutOffRescueCrashNoticeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext<Application>()

    @After fun restoreSeam() {
        CutOffRescueWorker.stepsFor = CutOffRescueWorker.defaultStepsFor
    }

    @Test
    fun a_crash_cut_off_reaches_the_status_card_as_a_crash_with_its_saved_length() {
        CutOffRescueWorker.stepsFor = { ctx -> RescueTestSteps(health = SavedCallSteps.PhoneSteps(ctx)) }
        val uri = Uri.parse("content://x/tree/doc/crash.ogg")

        runBlocking {
            CutOffRescueWorker.afterPublished(context, "crash.ogg", uri, "audio/ogg", 10L, 1_000L, 5_000L, crashed = true, savedMillis = 3_367L)
        }

        val facts = com.baba.callvault.data.health.SetupHealthStore(context).read()
        assertEquals(com.baba.callvault.data.health.FailureReason.CUT_OFF_CRASH, facts.lastFailureReason)
        assertEquals(3_367L, facts.lastFailureSavedMillis)
    }

    @Test
    fun a_cut_off_with_no_crash_evidence_keeps_the_phone_closed_wording() {
        CutOffRescueWorker.stepsFor = { ctx -> RescueTestSteps(health = SavedCallSteps.PhoneSteps(ctx)) }
        val uri = Uri.parse("content://x/tree/doc/closed.ogg")

        runBlocking { CutOffRescueWorker.afterPublished(context, "closed.ogg", uri, "audio/ogg", 10L, 1_000L, 5_000L) }

        assertEquals(com.baba.callvault.data.health.FailureReason.CUT_OFF, com.baba.callvault.data.health.SetupHealthStore(context).read().lastFailureReason)
    }

    @Test
    fun the_crash_notice_names_the_saved_length_and_still_hides_the_file_name_on_the_lock_screen() {
        org.robolectric.Shadows.shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

        com.baba.callvault.system.health.SilentFailureNotifier.noteCutOffRecordingSaved(
            context, "Alice Cohen 052.m4a", crashed = true, savedMillis = 107_000L,
        )

        val n = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.NotificationManager::class.java)).allNotifications.single()
        val text = n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertTrue(text, text.contains("1:47"))
        assertTrue(text, text.contains("Alice Cohen 052.m4a"))
        val locked = n.publicVersion.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertFalse(locked, locked.contains("Alice"))
    }
}
