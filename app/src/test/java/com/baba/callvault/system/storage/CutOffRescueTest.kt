/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.health.CallLogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Saving the part of a call that was recorded before the phone killed CallVault.
 *
 * A tester (OnePlus, 2026-09-28): the app was killed 13 minutes into a call, the recording died with it, and
 * the staged file sat in private storage where nobody could reach it. The rescue must never touch a
 * recording that is still being made, and must never delete anything that holds audio.
 */
class CutOffRescueTest {

    @Test
    fun `a crash exit at the moment the file stopped growing is called a crash`() {
        val cutAt = 1_790_000_000_000L
        val exits = listOf(CutOffRescuePolicy.ExitRecord(cutAt + 400L, crashed = true))
        assertEquals(CutOffRescuePolicy.CutOffCause.CRASH, CutOffRescuePolicy.causeFor(exits, cutAt))
    }

    @Test
    fun `a crash long before or after the cut is not blamed for it`() {
        val cutAt = 1_790_000_000_000L
        val early = listOf(CutOffRescuePolicy.ExitRecord(cutAt - 3_600_000L, crashed = true))
        val late = listOf(CutOffRescuePolicy.ExitRecord(cutAt + 3_600_000L, crashed = true))
        assertEquals(CutOffRescuePolicy.CutOffCause.PHONE_CLOSED, CutOffRescuePolicy.causeFor(early, cutAt))
        assertEquals(CutOffRescuePolicy.CutOffCause.PHONE_CLOSED, CutOffRescuePolicy.causeFor(late, cutAt))
    }

    @Test
    fun `a non-crash exit or no record keeps the phone-closed wording`() {
        val cutAt = 1_790_000_000_000L
        val killed = listOf(CutOffRescuePolicy.ExitRecord(cutAt + 100L, crashed = false))
        assertEquals(CutOffRescuePolicy.CutOffCause.PHONE_CLOSED, CutOffRescuePolicy.causeFor(killed, cutAt))
        assertEquals(CutOffRescuePolicy.CutOffCause.PHONE_CLOSED, CutOffRescuePolicy.causeFor(emptyList(), cutAt))
    }

    @Test
    fun `a staged file line says its size, its age and whether a recovery note sits beside it`() {
        assertEquals(
            "staging file ${com.baba.callvault.system.diagnostics.CallEndLog.safeName("rec_stage_1.ogg")}: 4096 bytes, 93s old, note=true",
            CutOffRescuePolicy.stagedFileLine("rec_stage_1.ogg", bytes = 4096L, ageMs = 93_400L, hasNote = true).render(),
        )
        assertEquals(
            "staging file ${com.baba.callvault.system.diagnostics.CallEndLog.safeName("x.ogg")}: 0 bytes, 0s old, note=false",
            CutOffRescuePolicy.stagedFileLine("x.ogg", bytes = 0L, ageMs = -5L, hasNote = false).render(),
        )
    }

    @Test
    fun `a staged file is described once until its size changes`() {
        val seen = CutOffRescuePolicy.StagedLineGate()
        assertTrue(seen.shouldLog("a.ogg", 10L))
        assertFalse(seen.shouldLog("a.ogg", 10L))
        assertTrue(seen.shouldLog("a.ogg", 20L))
        assertTrue(seen.shouldLog("b.ogg", 20L))
    }

    @Test
    fun `the saved length reads as minutes and seconds`() {
        assertEquals("0:03", CutOffRescuePolicy.savedLengthLabel(3_367L))
        assertEquals("1:47", CutOffRescuePolicy.savedLengthLabel(107_000L))
        assertEquals("1:02:09", CutOffRescuePolicy.savedLengthLabel(3_729_000L))
        assertEquals("0:00", CutOffRescuePolicy.savedLengthLabel(-5L))
    }

    private val note = StagingNote(
        folderUri = "content://com.android.externalstorage.documents/tree/primary%3Acallvault",
        fileName = "20260928_122607.511+0200_in_Anne=Frank.ogg",
        mimeType = "audio/ogg",
        startedAtMillis = 1_790_000_000_000L,
    )

    @Test
    fun a_note_survives_a_round_trip_even_with_an_equals_sign_in_the_name() {
        assertEquals(note, StagingNote.decode(note.encode()))
    }

    @Test
    fun a_damaged_note_reads_as_no_note_rather_than_a_wrong_one() {
        assertNull(StagingNote.decode("v=1\nfolder=content://x\n"))
        assertNull(StagingNote.decode(""))
        assertNull(StagingNote.decode("v=1\nfolder=x\nname=a.ogg\nmime=audio/ogg\nstarted=soon"))
    }

    @Test
    fun nothing_is_touched_while_a_call_is_up() {
        // The recorder host can still be writing the file after the app died — that is how a tester's app
        // restarted at 12:39 while his call ran on to 12:45.
        assertEquals(RescueDecision.WAIT, decide(callActive = true))
    }

    @Test
    fun a_paused_live_recording_is_left_alone_however_long_it_has_been_quiet() {
        // Review C12: a LINE call (item 108) stays in MODE_NORMAL, so "a call is up" reads false; paused for 90 s
        // its staged file looked abandoned, was published mid-call and deleted, and the rest of the call was lost.
        assertEquals(RescueDecision.WAIT, decide(ageMs = 10 * CutOffRescuePolicy.QUIET_MS, ownedByLiveRecording = true))
    }

    @Test
    fun a_staged_file_this_process_does_not_own_is_still_saved() {
        // After a kill the new process owns nothing, so a real cut-off is still rescued.
        assertEquals(RescueDecision.SAVE_NAMED, decide(ownedByLiveRecording = false))
    }

    @Test
    fun the_live_set_holds_a_file_from_its_start_until_its_end() {
        val file = java.io.File("/data/user/0/app/files/staging/rec_1.tmp")
        LiveStagingFiles.clearForTest()
        LiveStagingFiles.register(file)
        assertEquals(true, LiveStagingFiles.isLive(java.io.File(file.path)))
        LiveStagingFiles.release(file)
        assertEquals(false, LiveStagingFiles.isLive(file))
        LiveStagingFiles.release(null)
    }

    @Test
    fun a_file_written_moments_ago_is_left_alone() {
        assertEquals(RescueDecision.WAIT, decide(ageMs = CutOffRescuePolicy.QUIET_MS - 1))
    }

    @Test
    fun a_quiet_cut_off_recording_with_a_note_is_saved_under_its_own_name() {
        assertEquals(RescueDecision.SAVE_NAMED, decide())
    }

    @Test
    fun a_file_with_no_note_is_left_alone_never_reported() {
        // A no-note temp is unclassifiable — a real cut-off from an old build OR a normally-finished
        // call's orphaned temp. Reporting it "cut off" cried wolf on a pre-2.4.4 leftover (OP12,
        // 2026-09-29). So it is left in place, never published, never notified.
        assertEquals(RescueDecision.LEAVE_UNATTRIBUTED, decide(hasNote = false))
    }

    @Test
    fun an_empty_note_bearing_file_holds_no_audio_and_is_cleaned_up() {
        assertEquals(RescueDecision.DISCARD_EMPTY, decide(sizeBytes = 0))
        // A no-note file is left alone even when empty — we never touch what we cannot attribute.
        assertEquals(RescueDecision.LEAVE_UNATTRIBUTED, decide(hasNote = false, sizeBytes = 0))
    }



    // Which call the rescued recording belongs to, so the "call was not recorded" warning for it can be
    // replaced by the truth. A tester: call-log start 12:26:04, recording started 12:26:07, cut at 12:39.

    private val minute = 60_000L
    private val callStart = 1_000_000_000L
    private val theCall = CallLogEntry(startedAt = callStart, durationSeconds = 19 * 60, isIncoming = true, label = "Anne")
    private val earlierCall = CallLogEntry(startedAt = callStart - 60 * minute, durationSeconds = 120, isIncoming = false, label = "Bob")

    @Test
    fun the_call_that_was_up_when_the_recording_stopped_is_the_one_it_belongs_to() {
        val match = CutOffRescuePolicy.matchCall(listOf(theCall, earlierCall), recordingStartedAt = callStart + 3_000, cutAt = callStart + 13 * minute)
        assertEquals(theCall, match)
    }

    @Test
    fun a_file_without_a_note_is_matched_by_the_moment_it_was_cut_off() {
        assertEquals(theCall, CutOffRescuePolicy.matchCall(listOf(theCall, earlierCall), recordingStartedAt = null, cutAt = callStart + 13 * minute))
    }

    @Test
    fun no_call_matches_when_none_was_up_at_the_cut() {
        assertNull(CutOffRescuePolicy.matchCall(listOf(earlierCall), recordingStartedAt = null, cutAt = callStart + 13 * minute))
    }

    @Test
    fun a_call_that_started_long_before_the_recording_is_not_claimed() {
        // A long earlier call still "up" by duration must not be taken for this recording's call.
        val longEarlier = earlierCall.copy(durationSeconds = 90 * 60)
        assertNull(CutOffRescuePolicy.matchCall(listOf(longEarlier), recordingStartedAt = callStart + 3_000, cutAt = callStart + 13 * minute))
    }

    @Test
    fun a_saved_in_full_file_matches_the_call_that_ended_before_the_cut_even_minutes_earlier() {
        // The recording ran 2 min past the call's end: "up at cutAt" fails, "started with it, ended before the cut" holds.
        val cutAt = callStart + 19 * minute + 2 * minute + 30_000
        assertNull(CutOffRescuePolicy.matchCall(listOf(theCall), callStart + 3_000, cutAt))
        assertEquals(theCall, CutOffRescuePolicy.matchCompleteCall(listOf(theCall, earlierCall), callStart + 3_000, cutAt))
    }

    @Test
    fun a_saved_in_full_match_never_takes_a_call_that_ends_after_the_cut_or_started_long_before() {
        assertNull(CutOffRescuePolicy.matchCompleteCall(listOf(theCall), callStart + 3_000, callStart + 5 * minute))
        assertNull(CutOffRescuePolicy.matchCompleteCall(listOf(earlierCall), callStart + 3_000, callStart + 13 * minute))
    }

    @Test
    fun a_saved_in_full_match_without_a_start_time_claims_no_call() {
        assertNull(CutOffRescuePolicy.matchCompleteCall(listOf(earlierCall, theCall), null, callStart + 25 * minute))
    }

    // Review N1: a call that never connected leaves a 191-byte, 0.04 s Ogg: container headers and no audio.
    @Test
    fun `a staged file that holds only container headers is discarded, real audio never is`() {
        assertEquals(RescueDecision.DISCARD_EMPTY, decide(sizeBytes = 191))
        assertEquals(RescueDecision.DISCARD_EMPTY, decide(sizeBytes = CutOffRescuePolicy.NO_AUDIO_BELOW_BYTES - 1))
        assertEquals(RescueDecision.SAVE_NAMED, decide(sizeBytes = CutOffRescuePolicy.NO_AUDIO_BELOW_BYTES))
        assertEquals(RescueDecision.LEAVE_UNATTRIBUTED, decide(hasNote = false, sizeBytes = 191))
        assertEquals(RescueDecision.WAIT, decide(sizeBytes = 191, ageMs = CutOffRescuePolicy.QUIET_MS - 1))
    }

    private fun decide(
        hasNote: Boolean = true,
        sizeBytes: Long = 900_000,
        ageMs: Long = CutOffRescuePolicy.QUIET_MS,
        callActive: Boolean = false,
        ownedByLiveRecording: Boolean = false,
        confirmedStopped: Boolean = false,
    ) = CutOffRescuePolicy.decide(
        hasNote = hasNote, sizeBytes = sizeBytes, ageMs = ageMs, callActive = callActive,
        ownedByLiveRecording = ownedByLiveRecording, confirmedStopped = confirmedStopped,
    )

    // A file the recorder confirmed stopped skips the 90 s wait and the call-up check, but not a short quiet guard:
    // the recorder answers "not recording" before the muxer trailer is written.
    private val guard = CutOffRescuePolicy.CONFIRMED_QUIET_MS

    @Test
    fun `a confirmed-stopped file is saved once it has been quiet for the short guard, and only when no call is up`() {
        assertEquals(RescueDecision.SAVE_NAMED, decide(ageMs = guard, callActive = false, confirmedStopped = true))
        assertEquals(RescueDecision.WAIT, decide(ageMs = guard, callActive = true, confirmedStopped = true))
    }

    @Test
    fun `a stopped file whose call end is not proven waits for the call to be over, like any other`() {
        assertEquals(RescueDecision.WAIT, decide(ageMs = 10 * guard, callActive = true, confirmedStopped = true))
        assertEquals(RescueDecision.SAVE_NAMED, decide(ageMs = guard, callActive = false, confirmedStopped = true))
    }

    @Test
    fun `a marked file that keeps waiting is handed to the quiet-wait request after the re-check cap`() {
        assertFalse(CutOffRescuePolicy.handOverToQuietWait(0))
        assertFalse(CutOffRescuePolicy.handOverToQuietWait(CutOffRescuePolicy.CONFIRMED_MAX_RECHECKS - 2))
        assertTrue(CutOffRescuePolicy.handOverToQuietWait(CutOffRescuePolicy.CONFIRMED_MAX_RECHECKS - 1))
    }

    @Test
    fun `a confirmed-stopped file still being written is not saved yet`() {
        assertEquals(RescueDecision.WAIT, decide(ageMs = 0, confirmedStopped = true))
        assertEquals(RescueDecision.WAIT, decide(ageMs = guard - 1, confirmedStopped = true))
    }

    @Test
    fun `a confirmed-stopped file still held by a live recording here is never touched`() {
        assertEquals(RescueDecision.WAIT, decide(ageMs = 10 * guard, ownedByLiveRecording = true, confirmedStopped = true))
    }

    @Test
    fun `a confirmed-stopped file keeps the note rules`() {
        assertEquals(RescueDecision.DISCARD_EMPTY, decide(sizeBytes = 0, ageMs = guard, confirmedStopped = true))
        assertEquals(RescueDecision.LEAVE_UNATTRIBUTED, decide(hasNote = false, ageMs = guard, confirmedStopped = true))
    }

    @Test
    fun `a file not confirmed stopped still waits for quiet`() {
        assertEquals(RescueDecision.WAIT, decide(ageMs = 1, confirmedStopped = false))
    }

    @Test
    fun `back-off starts only after an unbroken hour of waiting for a call`() {
        val now = 10L * 60 * 60_000L
        assertFalse(CutOffRescuePolicy.shouldBackOff(0L, now))
        assertFalse(CutOffRescuePolicy.shouldBackOff(now - CutOffRescuePolicy.BUSY_BACKOFF_AFTER_MS + 1, now))
        assertTrue(CutOffRescuePolicy.shouldBackOff(now - CutOffRescuePolicy.BUSY_BACKOFF_AFTER_MS, now))
    }

    @Test
    fun `a staged file that is gone is forgotten by the gate so a new file under its name is described again`() {
        val gate = CutOffRescuePolicy.StagedLineGate()
        assertTrue(gate.shouldLog("a.ogg", 10L))
        gate.retain(setOf("b.ogg"))
        assertTrue(gate.shouldLog("a.ogg", 10L))
    }
}
