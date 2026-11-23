/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.server.StuckCause
import com.baba.callvault.services.recording.MicOpHealPolicy.FailureKind
import com.baba.callvault.services.recording.MicOpHealPolicy.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The order of the heal's steps (owner decision 2026-11-23: clear the mic AND keep the recorder up). */
class MicOpHealStepsTest {

    private fun next(
        shizuku: Boolean = false,
        tried: Set<Step> = emptySet(),
        cause: StuckCause? = null,
        respawnAvailable: Boolean = true,
        canRelaunch: Boolean = false,
    ) = MicOpHealPolicy.nextStep(shizuku, tried, cause, respawnAvailable, canRelaunch)

    @Test
    fun releasing_in_place_always_comes_first_in_both_modes() {
        assertEquals(Step.RELEASE_IN_PLACE, next(shizuku = false))
        assertEquals(Step.RELEASE_IN_PLACE, next(shizuku = true, canRelaunch = true))
    }

    @Test
    fun an_orphan_in_standalone_mode_respawns_the_recorder_with_no_way_back_needed() {
        for (cause in listOf(StuckCause.ORPHAN, StuckCause.OURS_STILL_LIVE, StuckCause.OURS_UNTRACKED, StuckCause.UNKNOWN, null)) {
            assertEquals(cause.toString(), Step.SELF_RESPAWN, next(tried = setOf(Step.RELEASE_IN_PLACE), cause = cause, canRelaunch = false))
        }
    }

    @Test
    fun another_shell_process_holding_the_op_gives_up_in_standalone_mode() {
        assertEquals(Step.GIVE_UP, next(tried = setOf(Step.RELEASE_IN_PLACE), cause = StuckCause.OTHER_SHELL))
    }

    @Test
    fun without_the_respawn_call_the_daemon_is_ended_only_if_the_keep_alive_can_bring_it_back() {
        val tried = setOf(Step.RELEASE_IN_PLACE)
        assertEquals(Step.DESTROY_AND_KEEP_ALIVE, next(tried = tried, cause = StuckCause.ORPHAN, respawnAvailable = false, canRelaunch = true))
        assertEquals(Step.GIVE_UP, next(tried = tried, cause = StuckCause.ORPHAN, respawnAvailable = false, canRelaunch = false))
    }

    @Test
    fun each_step_is_tried_once() {
        assertEquals(Step.GIVE_UP, next(tried = setOf(Step.RELEASE_IN_PLACE, Step.SELF_RESPAWN), cause = StuckCause.ORPHAN, canRelaunch = true))
        assertEquals(
            Step.GIVE_UP,
            next(tried = setOf(Step.RELEASE_IN_PLACE, Step.DESTROY_AND_KEEP_ALIVE), cause = StuckCause.ORPHAN, respawnAvailable = false, canRelaunch = true),
        )
    }

    @Test
    fun shizuku_mode_keeps_its_replace_path_when_shizuku_runs() {
        val tried = setOf(Step.RELEASE_IN_PLACE)
        assertEquals(Step.SHIZUKU_REPLACE, next(shizuku = true, tried = tried, cause = StuckCause.ORPHAN, canRelaunch = true))
        // The old path replaced it whatever held the op; unchanged.
        assertEquals(Step.SHIZUKU_REPLACE, next(shizuku = true, tried = tried, cause = StuckCause.OTHER_SHELL, canRelaunch = true))
        assertEquals(Step.GIVE_UP, next(shizuku = true, tried = tried, cause = StuckCause.ORPHAN, canRelaunch = false))
        assertEquals(Step.GIVE_UP, next(shizuku = true, tried = tried + Step.SHIZUKU_REPLACE, cause = StuckCause.ORPHAN, canRelaunch = true))
    }

    @Test
    fun the_wireless_debugging_switch_is_never_a_step() {
        // The only steps are the five; none switches Wireless debugging on. The keep-alive may, after a destroy, as before.
        assertEquals(5, Step.values().size)
    }

    @Test
    fun every_failure_has_its_own_specific_message_naming_the_cause() {
        val messages = FailureKind.values().associateWith { MicOpHealPolicy.userMessage(it, "DETAIL") }
        assertTrue(messages.values.all { it.isNotBlank() })
        assertEquals("every message differs", messages.size, messages.values.toSet().size)
        assertTrue(messages.getValue(FailureKind.OTHER_SHELL_PROCESS).contains("DETAIL"))
        assertTrue(messages.getValue(FailureKind.SUCCESSOR_DID_NOT_START).contains("DETAIL"))
        assertTrue(messages.getValue(FailureKind.SHIZUKU_NOT_RUNNING).contains("Shizuku"))
    }

    @Test
    fun only_a_failure_that_waiting_can_change_stays_pending() {
        assertFalse(MicOpHealPolicy.staysPending(FailureKind.OTHER_SHELL_PROCESS))
        assertTrue(MicOpHealPolicy.staysPending(FailureKind.SUCCESSOR_DID_NOT_START))
        assertTrue(MicOpHealPolicy.staysPending(FailureKind.SHIZUKU_NOT_RUNNING))
        assertTrue(MicOpHealPolicy.staysPending(FailureKind.NO_WAY_TO_RESTART))
        assertTrue(MicOpHealPolicy.staysPending(FailureKind.MIC_OP_UNREADABLE))
        assertFalse(MicOpHealPolicy.staysPending(FailureKind.STILL_HELD_AFTER_REPLACE))
    }
}
