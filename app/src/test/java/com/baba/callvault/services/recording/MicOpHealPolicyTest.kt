/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.MicOpHealPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * When a stuck microphone indicator is healed by replacing the recorder daemon.
 *
 * A capture AudioFlinger invalidates mid-call leaves the shell uid's RECORD_AUDIO op running after the call,
 * and no stop or release on that track finishes it (rc14, tester's OnePlus 13, 2026-09-11). Replacing the daemon
 * process always does. Replacing it at the wrong moment costs a recording, so every rule here is about not doing
 * that.
 */
class MicOpHealPolicyTest {

    private val minute = 60_000L

    private fun decide(
        shellMicOpsHeld: Int = 1,
        callOrRecordingActive: Boolean = false,
        lastHealAtMs: Long? = null,
        nowMs: Long = 100 * minute,
        strayCapturesHeld: Int = 0,
        appProxyHeld: Boolean = false,
    ) = MicOpHealPolicy.decide(shellMicOpsHeld, callOrRecordingActive, lastHealAtMs, nowMs, strayCapturesHeld, appProxyHeld)

    @Test
    fun a_stuck_op_after_the_call_is_healed() {
        assertEquals(Decision.HEAL, decide())
    }

    @Test
    fun nothing_is_done_when_no_shell_mic_op_is_running() {
        assertEquals(Decision.NOTHING_HELD, decide(shellMicOpsHeld = 0))
    }

    /** A running op during a call is the recording itself, not a leak — and killing the daemon would end it. */
    @Test
    fun never_while_a_call_or_recording_is_active() {
        assertEquals(Decision.CALL_ACTIVE, decide(callOrRecordingActive = true))
    }

    /** Shizuku mode runs no daemon of ours to replace, and its host is not ours to kill. */
    @Test
    fun shizuku_mode_relaunches_whenever_shizuku_runs() {
        // Shizuku mode is no longer left out: its recorder is CallVault's own service (2026-11-07).
        assertEquals(true, MicOpHealPolicy.canRelaunchShizuku(shizukuReady = true))
        assertEquals(false, MicOpHealPolicy.canRelaunchShizuku(shizukuReady = false))
    }

    /**
     * If the op survives a replacement it belongs to something else running as shell, and replacing the daemon
     * again would only churn it after every call.
     */
    @Test
    fun not_again_within_the_cooldown() {
        val now = 100 * minute
        assertEquals(Decision.COOLING_DOWN, decide(lastHealAtMs = now - 2 * minute, nowMs = now))
        assertEquals(Decision.HEAL, decide(lastHealAtMs = now - MicOpHealPolicy.COOLDOWN_MS - 1, nowMs = now))
    }

    // BabApps #414: a capture can stay registered with the recorder (or held by the app's handoff proxy) with no mic op.

    @Test
    fun a_registered_capture_with_no_op_and_no_call_is_released() {
        assertEquals(Decision.RELEASE_STRAY, decide(shellMicOpsHeld = 0, strayCapturesHeld = 1))
    }

    @Test
    fun a_held_app_handoff_proxy_with_no_op_and_no_call_is_released() {
        assertEquals(Decision.RELEASE_STRAY, decide(shellMicOpsHeld = 0, appProxyHeld = true))
    }

    @Test
    fun registered_captures_during_a_call_are_the_recording_itself_and_are_left_alone() {
        assertEquals(Decision.CALL_ACTIVE, decide(shellMicOpsHeld = 0, strayCapturesHeld = 2, callOrRecordingActive = true))
        assertEquals(Decision.CALL_ACTIVE, decide(shellMicOpsHeld = 0, appProxyHeld = true, callOrRecordingActive = true))
    }

    @Test
    fun nothing_registered_and_no_op_is_still_nothing_held() {
        assertEquals(Decision.NOTHING_HELD, decide(shellMicOpsHeld = 0, strayCapturesHeld = 0, appProxyHeld = false))
    }

    @Test
    fun a_running_op_still_heals_as_before_whatever_is_registered() {
        assertEquals(Decision.HEAL, decide(shellMicOpsHeld = 1, strayCapturesHeld = 1))
        assertEquals(Decision.COOLING_DOWN, decide(shellMicOpsHeld = 1, strayCapturesHeld = 1, lastHealAtMs = 99 * minute))
    }

    /** The in-place release ends nothing, so a recent replacement is no reason to leave a leaked capture. */
    @Test
    fun a_stray_release_is_not_held_back_by_the_replacement_cooldown() {
        assertEquals(Decision.RELEASE_STRAY, decide(shellMicOpsHeld = 0, strayCapturesHeld = 1, lastHealAtMs = 99 * minute))
    }

    // A leftover capture that cannot be released is re-checked from screen-on / Wi-Fi / WD at most every 15 min; a call end always re-runs it.

    @Test
    fun a_pending_stray_check_is_not_taken_again_within_fifteen_minutes() {
        val p = MicOpHealPolicy.Pending()
        p.set(CheckAfter.CARRIER_RECORDING, strayAtMs = 100 * minute)
        assertEquals(null, p.take(nowMs = 100 * minute + 14 * minute))
        assertEquals(true, p.isPending)
    }

    @Test
    fun a_pending_stray_check_is_taken_after_fifteen_minutes() {
        val p = MicOpHealPolicy.Pending()
        p.set(CheckAfter.CARRIER_RECORDING, strayAtMs = 100 * minute)
        assertEquals(CheckAfter.CARRIER_RECORDING, p.take(nowMs = 100 * minute + 15 * minute))
        assertEquals(false, p.isPending)
    }

    @Test
    fun any_other_pending_check_is_taken_at_once() {
        val p = MicOpHealPolicy.Pending()
        p.set(CheckAfter.CARRIER_RECORDING)
        assertEquals(CheckAfter.CARRIER_RECORDING, p.take(nowMs = 0))
    }
}
