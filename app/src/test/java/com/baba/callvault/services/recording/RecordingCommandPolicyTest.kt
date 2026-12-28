/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.RecordingCommandPolicy.Handling
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * How the recording service treats each command — whether it posts its notification first, and whether
 * a command with no call behind it may keep the service alive.
 *
 * Three reports (the maintainer's OP12, a Samsung user, a LAVA LXX508) saw "Call in progress — Press to
 * start recording" stay after the call. The LAVA log showed the chain: the STOP re-posted the recording
 * notification on its way out, Android delivered that post after the keep-alive had put "Ready" back, and
 * from then on every Pause, swipe or Record on the leftover started a fresh service with no call — which
 * re-posted it again, or raised "unexpected error".
 */
class RecordingCommandPolicyTest {

    private fun handling(action: String?, hasCall: Boolean) = RecordingCommandPolicy.handling(action, hasCall)

    @Test
    fun a_start_or_standby_always_posts_first_because_android_requires_it() {
        // Both arrive through startForegroundService, which must be answered with startForeground.
        listOf(RecordingForegroundService.ACTION_START_RECORDING, RecordingForegroundService.ACTION_STANDBY)
            .forEach { action ->
                assertEquals(action, Handling.POST_THEN_HANDLE, handling(action, hasCall = true))
                assertEquals(action, Handling.POST_THEN_HANDLE, handling(action, hasCall = false))
            }
    }

    @Test
    fun a_stop_posts_nothing() {
        // The post a stop used to make is the one that landed late and stuck.
        assertEquals(Handling.HANDLE_ONLY, handling(RecordingForegroundService.ACTION_STOP_RECORDING, hasCall = true))
        assertEquals(Handling.HANDLE_ONLY, handling(RecordingForegroundService.ACTION_STOP_RECORDING, hasCall = false))
    }

    @Test
    fun notification_actions_during_a_call_are_handled_as_before() {
        listOf(
            RecordingForegroundService.ACTION_NOTIFICATION_DISMISSED,
            RecordingForegroundService.ACTION_PAUSE_RECORDING,
            RecordingForegroundService.ACTION_RESUME_RECORDING,
            RecordingForegroundService.ACTION_FLAG_MOMENT,
        ).forEach { action -> assertEquals(action, Handling.HANDLE_ONLY, handling(action, hasCall = true)) }
    }

    @Test
    fun a_manual_record_during_a_call_posts_preparing_first() {
        assertEquals(Handling.POST_THEN_HANDLE, handling(RecordingForegroundService.ACTION_MANUAL_START, hasCall = true))
    }

    @Test
    fun any_notification_action_with_no_call_behind_it_ends_the_service() {
        // The LAVA sequence: Pause 30 s after the call, then a swipe, then Record.
        listOf(
            RecordingForegroundService.ACTION_NOTIFICATION_DISMISSED,
            RecordingForegroundService.ACTION_PAUSE_RECORDING,
            RecordingForegroundService.ACTION_RESUME_RECORDING,
            RecordingForegroundService.ACTION_FLAG_MOMENT,
            RecordingForegroundService.ACTION_MANUAL_START,
            null,
        ).forEach { action -> assertEquals("$action", Handling.END_ORPHAN, handling(action, hasCall = false)) }
    }

    // ── C86: a second start while the first is still Starting ──────────────────────────

    @Test
    fun a_second_start_while_the_first_is_still_starting_is_a_duplicate() {
        assertEquals(true, RecordingCommandPolicy.isDuplicateStart(
            hasSession = false, isCurrentlyRecording = false, isStarting = true, stopRequested = false))
    }

    @Test
    fun a_start_after_a_stop_is_the_next_call_and_is_never_dropped() {
        // The first start is being aborted by the STOP; the START that follows belongs to the next call.
        assertEquals(false, RecordingCommandPolicy.isDuplicateStart(
            hasSession = false, isCurrentlyRecording = false, isStarting = true, stopRequested = true))
    }

    @Test
    fun a_start_with_nothing_under_way_is_not_a_duplicate() {
        assertEquals(false, RecordingCommandPolicy.isDuplicateStart(
            hasSession = false, isCurrentlyRecording = false, isStarting = false, stopRequested = false))
    }

    @Test
    fun a_start_over_a_session_or_a_live_recording_is_still_a_duplicate() {
        assertEquals(true, RecordingCommandPolicy.isDuplicateStart(true, false, false, false))
        assertEquals(true, RecordingCommandPolicy.isDuplicateStart(false, true, false, false))
    }

    // ── Standby notice on the SIM that is not auto-recorded ────────────────────────────

    @Test
    fun a_swipe_during_the_call_reposts_the_standby_notice() {
        assertEquals(true, RecordingCommandPolicy.repostDismissed(stopRequested = false))
    }

    @Test
    fun removing_the_notice_at_hang_up_does_not_repost_it() {
        // The non-recorded SIM posts "Call in progress — Not recording" with no recording engine.
        // Stop removes that notice, and the removal arrives as a dismiss. Reposting it leaves the
        // notice in the shade after the call, because nothing else will stop it.
        assertEquals(false, RecordingCommandPolicy.repostDismissed(stopRequested = true))
    }
}
