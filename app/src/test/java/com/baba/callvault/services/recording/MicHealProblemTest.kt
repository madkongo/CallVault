/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.MicHealProblem.Shown
import com.baba.callvault.services.recording.MicHealProblem.State
import com.baba.callvault.services.recording.MicOpHealPolicy.FailureKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicHealProblemTest {

    private fun after(vararg failures: FailureKind?): State = failures.fold(State.NONE) { s, f -> MicHealProblem.next(s, f) }

    @Test
    fun another_process_holding_the_mic_is_shown_at_once_and_notifies() {
        val s = after(FailureKind.OTHER_SHELL_PROCESS)
        assertEquals(Shown.HELD_BY_OTHER, MicHealProblem.shown(s))
        assertTrue(MicHealProblem.notifies(s))
    }

    @Test
    fun a_mic_still_held_after_a_restart_is_shown_but_does_not_notify() {
        val s = after(FailureKind.STILL_HELD_AFTER_REPLACE)
        assertEquals(Shown.HELD_BY_OTHER, MicHealProblem.shown(s))
        assertFalse(MicHealProblem.notifies(s))
    }

    @Test
    fun a_restart_that_did_not_start_is_shown_only_after_three_in_a_row_and_never_notifies() {
        assertNull(MicHealProblem.shown(after(FailureKind.SUCCESSOR_DID_NOT_START)))
        assertNull(MicHealProblem.shown(after(FailureKind.SUCCESSOR_DID_NOT_START, FailureKind.SUCCESSOR_DID_NOT_START)))
        val three = after(FailureKind.SUCCESSOR_DID_NOT_START, FailureKind.SUCCESSOR_DID_NOT_START, FailureKind.SUCCESSOR_DID_NOT_START)
        assertEquals(Shown.RESTART_FAILED, MicHealProblem.shown(three))
        assertFalse(MicHealProblem.notifies(three))
    }

    @Test
    fun a_clear_heal_or_another_kind_of_failure_breaks_the_streak() {
        val broken = after(FailureKind.SUCCESSOR_DID_NOT_START, FailureKind.SUCCESSOR_DID_NOT_START, null, FailureKind.SUCCESSOR_DID_NOT_START)
        assertEquals(1, broken.streak)
        val other = after(FailureKind.SUCCESSOR_DID_NOT_START, FailureKind.SUCCESSOR_DID_NOT_START, FailureKind.OLD_RECORDER, FailureKind.SUCCESSOR_DID_NOT_START)
        assertEquals(1, other.streak)
    }

    @Test
    fun a_backoff_or_a_busy_recorder_says_nothing_new_so_the_stored_state_stays() {
        for (k in listOf(FailureKind.RESPAWN_BACKING_OFF, FailureKind.RECORDER_BUSY)) {
            val three = after(FailureKind.SUCCESSOR_DID_NOT_START, FailureKind.SUCCESSOR_DID_NOT_START, FailureKind.SUCCESSOR_DID_NOT_START, k)
            assertEquals(k.name, Shown.RESTART_FAILED, MicHealProblem.shown(three))
            assertEquals(k.name, 3, three.streak)
            val other = after(FailureKind.OTHER_SHELL_PROCESS, k)
            assertTrue("the other-holder notification is not cleared by $k", MicHealProblem.notifies(other))
        }
    }

    @Test
    fun kinds_with_nothing_for_the_user_to_do_are_log_only() {
        for (k in listOf(FailureKind.RECORDER_BUSY, FailureKind.RESPAWN_BACKING_OFF, FailureKind.OLD_RECORDER, FailureKind.SHIZUKU_NOT_RUNNING, FailureKind.MIC_OP_UNREADABLE)) {
            assertNull(k.name, MicHealProblem.shown(after(k)))
        }
    }

    @Test
    fun a_clear_state_shows_nothing() {
        assertNull(MicHealProblem.shown(State.NONE))
        assertNull(MicHealProblem.shown(after(FailureKind.OTHER_SHELL_PROCESS, null)))
    }

    @Test
    fun the_state_survives_the_preferences_text() {
        val s = after(FailureKind.SUCCESSOR_DID_NOT_START, FailureKind.SUCCESSOR_DID_NOT_START)
        assertEquals(s, MicHealProblem.decode(MicHealProblem.encode(s)))
        assertEquals(State.NONE, MicHealProblem.decode(MicHealProblem.encode(State.NONE)))
        assertEquals(State.NONE, MicHealProblem.decode(null))
        assertEquals(State.NONE, MicHealProblem.decode("NOT_A_KIND:x"))
    }

    @Test
    fun the_apps_own_capture_still_running_is_shown_at_once_never_as_another_holder_and_does_not_notify() {
        val s = after(FailureKind.OWN_CAPTURE_RUNNING)
        assertEquals(Shown.OWN_CAPTURE, MicHealProblem.shown(s))
        assertFalse(MicHealProblem.notifies(s))
    }

    @Test
    fun a_stray_failure_changes_nothing_the_user_sees_and_keeps_what_was_stored() {
        val held = MicHealProblem.State(MicOpHealPolicy.FailureKind.OTHER_SHELL_PROCESS, 1)
        assertEquals(held, MicHealProblem.next(held, MicOpHealPolicy.FailureKind.STRAYS_REMAIN))
        assertEquals(null, MicHealProblem.shown(MicHealProblem.State(MicOpHealPolicy.FailureKind.STRAYS_REMAIN, 1)))
        assertEquals(false, MicHealProblem.notifies(MicHealProblem.State(MicOpHealPolicy.FailureKind.STRAYS_REMAIN, 1)))
    }
}
