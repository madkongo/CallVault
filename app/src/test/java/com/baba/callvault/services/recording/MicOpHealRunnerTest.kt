/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.server.RecordingConfigFact
import com.baba.callvault.server.ReleasedCapture
import com.baba.callvault.server.StrayReleaseReport
import com.baba.callvault.services.recording.MicOpHealPolicy.FailureKind
import com.baba.callvault.services.recording.MicOpHealPolicy.Step
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MicHealLines as M
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicOpHealRunnerTest {

    private class Ports : MicOpHealPorts {
        val calls = mutableListOf<String>()
        val lines = mutableListOf<String>()
        /** Ops after each step; a step not listed leaves the op running. */
        val clearedBy = mutableSetOf<String>()
        var cleared = false
        var callActiveAfterCalls: Int? = null // call becomes active once this many step calls happened
        var release: StrayReleaseReport? = report(after = emptyList())
        var respawnOutcome = RespawnOutcome(RespawnOutcome.Kind.ARRIVED, MicHealText.arrived(1200, 1100, "started from pid=1", true))
        var shizukuOk = true
        var opsReadable = true

        override fun callActive(): Boolean { calls += "callActive"; return callActiveAfterCalls?.let { n -> calls.count { it == "release" || it == "respawn" || it == "shizuku" } >= n } ?: false }
        override fun heldOps(): List<String>? = if (!opsReadable) null else if (cleared) emptyList() else listOf("since 10:00")
        override fun releaseInPlace(): StrayReleaseReport? { calls += "release"; if ("release" in clearedBy) { cleared = true; strays = 0 }; return release }
        override fun respawn(): RespawnOutcome { calls += "respawn"; if ("respawn" in clearedBy && respawnOutcome.kind == RespawnOutcome.Kind.ARRIVED) cleared = true; return respawnOutcome }
        override fun shizukuReplace(): Boolean { calls += "shizuku"; if ("shizuku" in clearedBy) cleared = true; return shizukuOk }
        var appSide: SafeLine? = SafeLine.of(M.AS_RELEASED, Arg.seq(3), Arg.line(SafeLine.of(M.AS_AGE, Arg.seconds(95))))
        var appCaptureStillRunning = false
        override fun releaseAppSide(): AppSideOutcome { calls += "appside"; return AppSideOutcome(appSide, appCaptureStillRunning) }
        override fun log(line: SafeLine) { lines += line.render() }
        /** Captures still registered; a release that clears the op empties it. */
        var strays = 0
        override fun strayHeld(): Int = strays
    }

    private companion object {
        fun report(after: List<RecordingConfigFact>?, refused: String? = null) = StrayReleaseReport(
            2000, 100, refused, setOf(7), listOf(ReleasedCapture("direct", 7, true, null)), 0,
            listOf(RecordingConfigFact(2000, 100, 7, 1)), after,
        )
    }

    /** The sentence the heal gave for its failure, as the log writes it. */
    private val HealResult.text: String get() = message!!.line().render()

    private fun steps(p: Ports) = p.calls.filter { it != "callActive" && it != "appside" }

    @Test
    fun a_leaked_capture_is_cleared_by_the_release_alone_and_nothing_is_ended() {
        val p = Ports().apply { clearedBy += "release" }
        val r = MicOpHealRunner(p).run(shizuku = false, canRelaunch = false)
        assertEquals(HealResult.Outcome.CLEARED, r.outcome)
        assertEquals(Step.RELEASE_IN_PLACE, r.clearedBy)
        assertFalse(r.replacedProcess)
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun the_orphan_is_cleared_by_the_successor_even_with_no_way_back_for_the_keep_alive() {
        val p = Ports().apply { clearedBy += "respawn" }
        val r = MicOpHealRunner(p).run(shizuku = false, canRelaunch = false)
        assertEquals(HealResult.Outcome.CLEARED, r.outcome)
        assertEquals(Step.SELF_RESPAWN, r.clearedBy)
        assertTrue(r.replacedProcess)
        assertEquals(listOf("release", "respawn"), steps(p))
    }

    @Test
    fun another_shell_process_is_reported_with_its_pid_and_nothing_is_ended() {
        val p = Ports().apply { release = report(after = listOf(RecordingConfigFact(2000, 5555, 99, 1))) }
        val r = MicOpHealRunner(p).run(shizuku = false, canRelaunch = true)
        assertEquals(HealResult.Outcome.FAILED, r.outcome)
        assertEquals(FailureKind.OTHER_SHELL_PROCESS, r.failure)
        assertTrue(r.text, r.text.contains("5555"))
        assertFalse(r.replacedProcess)
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun a_successor_that_never_arrives_is_a_specific_failure_and_the_old_daemon_stays() {
        val p = Ports().apply { respawnOutcome = RespawnOutcome(RespawnOutcome.Kind.TIMED_OUT, MicHealText.noSuccessor(10_000, "started from pid=1")) }
        val r = MicOpHealRunner(p).run(shizuku = false, canRelaunch = true)
        assertEquals(FailureKind.SUCCESSOR_DID_NOT_START, r.failure)
        assertTrue(r.text.contains("no successor within 10000 ms"))
        assertFalse(r.replacedProcess)
    }

    @Test
    fun a_refused_respawn_is_the_same_failure_with_its_reason() {
        val p = Ports().apply { respawnOutcome = RespawnOutcome(RespawnOutcome.Kind.REFUSED, MicHealText.answer("refused: the nonce is not valid")) }
        val r = MicOpHealRunner(p).run(shizuku = false, canRelaunch = true)
        assertEquals(FailureKind.SUCCESSOR_DID_NOT_START, r.failure)
        assertTrue(r.text.contains("the nonce is not valid"))
    }

    @Test
    fun an_older_daemon_without_the_respawn_call_is_left_running_and_reported() {
        val p = Ports().apply { respawnOutcome = RespawnOutcome(RespawnOutcome.Kind.UNSUPPORTED) }
        val r = MicOpHealRunner(p).run(shizuku = false, canRelaunch = true)
        assertEquals(FailureKind.OLD_RECORDER, r.failure)
        assertFalse(r.replacedProcess)
        assertEquals(listOf("release", "respawn"), steps(p))
    }

    @Test
    fun a_recorder_from_another_apk_goes_to_the_normal_replacement_not_the_respawn_failure() {
        val p = Ports().apply { respawnOutcome = RespawnOutcome(RespawnOutcome.Kind.STALE_APK, MicHealText.answer("refused: stale apk: this recorder runs from /old.apk but the app is /new.apk")) }
        val r = MicOpHealRunner(p).run(false, true)
        assertEquals(FailureKind.OLD_RECORDER, r.failure)
        assertFalse("not a failed attempt: no backoff", r.respawnAttempted)
        assertFalse(r.replacedProcess)
    }

    @Test
    fun nothing_is_done_when_a_call_is_active_at_the_start_or_starts_between_steps() {
        val atStart = Ports().apply { callActiveAfterCalls = 0 }
        assertEquals(HealResult.Outcome.CALL_STARTED, MicOpHealRunner(atStart).run(false, true).outcome)
        assertEquals(emptyList<String>(), steps(atStart))

        val between = Ports().apply { callActiveAfterCalls = 1 }
        val r = MicOpHealRunner(between).run(false, true)
        assertEquals(HealResult.Outcome.CALL_STARTED, r.outcome)
        assertEquals("the release ran, the respawn did not", listOf("release"), steps(between))
    }

    @Test
    fun a_release_the_recorder_refused_because_a_recording_runs_stops_the_heal() {
        val p = Ports().apply { release = report(after = null, refused = "a recording is running; nothing released") }
        val r = MicOpHealRunner(p).run(false, true)
        assertEquals(HealResult.Outcome.CALL_STARTED, r.outcome)
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun a_release_refused_because_a_handoff_record_is_held_is_a_busy_failure_that_is_looked_at_again() {
        val p = Ports().apply { release = report(after = null, refused = "a handoff record is held") }
        val r = MicOpHealRunner(p).run(false, true)
        assertEquals(HealResult.Outcome.FAILED, r.outcome)
        assertEquals(FailureKind.RECORDER_BUSY, r.failure)
        assertTrue(MicOpHealPolicy.staysPending(FailureKind.RECORDER_BUSY))
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun a_respawn_held_off_by_the_backoff_is_not_attempted_and_says_so() {
        val p = Ports()
        val r = MicOpHealRunner(p).run(false, true, respawnBlockedForMs = 15 * 60_000L)
        assertEquals(FailureKind.RESPAWN_BACKING_OFF, r.failure)
        assertFalse("respawn" in p.calls)
        assertFalse(r.respawnAttempted)
        assertFalse(MicOpHealPolicy.staysPending(FailureKind.RESPAWN_BACKING_OFF))
    }

    @Test
    fun an_attempt_is_reported_whatever_its_outcome_but_an_unsupported_call_is_not_one() {
        for (kind in listOf(RespawnOutcome.Kind.ARRIVED, RespawnOutcome.Kind.TIMED_OUT, RespawnOutcome.Kind.REFUSED)) {
            val p = Ports().apply { respawnOutcome = RespawnOutcome(kind, MicHealText.answer("started from pid=1")) }
            assertTrue(kind.name, MicOpHealRunner(p).run(false, true).respawnAttempted)
        }
        val p = Ports().apply { respawnOutcome = RespawnOutcome(RespawnOutcome.Kind.UNSUPPORTED) }
        assertFalse(MicOpHealRunner(p).run(false, true).respawnAttempted)
    }

    @Test
    fun the_apps_own_leftover_handoff_proxy_is_released_before_step_a_and_again_before_the_respawn() {
        val p = Ports().apply { clearedBy += "respawn" }
        val r = MicOpHealRunner(p).run(false, true)
        assertEquals(listOf("appside", "release", "appside", "respawn"), p.calls.filter { it != "callActive" })
        assertTrue(r.appSideReleased!!.render().contains("released"))
        assertTrue(p.lines.any { it.contains("app side") && it.contains("session 3") })
    }

    @Test
    fun an_own_capture_that_will_not_stop_ends_the_heal_before_step_a_with_its_own_failure() {
        val p = Ports().apply { appSide = SafeLine.of(M.AS_STILL_RUNNING, Arg.seq(3), Arg.flag(true), Arg.flag(true), Arg.flag(true)); appCaptureStillRunning = true }
        val r = MicOpHealRunner(p).run(false, true)
        assertEquals(HealResult.Outcome.FAILED, r.outcome)
        assertEquals(FailureKind.OWN_CAPTURE_RUNNING, r.failure)
        assertFalse(r.text.contains("another process"))
        assertTrue(r.text, r.text.contains("own call capture is still running"))
        assertEquals(listOf("appside"), p.calls.filter { it != "callActive" })
        assertTrue(MicOpHealPolicy.staysPending(FailureKind.OWN_CAPTURE_RUNNING))
    }

    @Test
    fun an_app_side_release_that_finds_nothing_leaves_no_note() {
        val p = Ports().apply { appSide = null; clearedBy += "release" }
        val r = MicOpHealRunner(p).run(false, true)
        assertNull(r.appSideReleased)
        assertEquals(listOf("appside", "release"), p.calls.filter { it != "callActive" })
    }

    @Test
    fun shizuku_mode_replaces_the_recorder_after_the_release_as_before() {
        val p = Ports().apply { clearedBy += "shizuku" }
        val r = MicOpHealRunner(p).run(shizuku = true, canRelaunch = true)
        assertEquals(Step.SHIZUKU_REPLACE, r.clearedBy)
        assertTrue(r.replacedProcess)
        assertEquals(listOf("release", "shizuku"), steps(p))
        assertFalse("respawn" in p.calls)
    }

    @Test
    fun shizuku_not_running_is_its_own_failure_and_nothing_is_replaced() {
        val p = Ports()
        val r = MicOpHealRunner(p).run(shizuku = true, canRelaunch = false)
        assertEquals(FailureKind.SHIZUKU_NOT_RUNNING, r.failure)
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun an_op_that_survives_a_replacement_is_held_by_something_else() {
        val p = Ports() // respawn arrives but the op stays
        val r = MicOpHealRunner(p).run(false, true)
        assertEquals(FailureKind.STILL_HELD_AFTER_REPLACE, r.failure)
        assertTrue("the process WAS replaced, so the cooldown applies", r.replacedProcess)
    }

    @Test
    fun an_unreadable_op_after_a_step_stops_further_steps() {
        val p = Ports().apply { opsReadable = false }
        val r = MicOpHealRunner(p).run(false, true)
        assertEquals(FailureKind.MIC_OP_UNREADABLE, r.failure)
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun a_recorder_without_the_release_call_still_goes_on_to_the_respawn() {
        val p = Ports().apply { release = null; clearedBy += "respawn" }
        val r = MicOpHealRunner(p).run(false, false)
        assertEquals(HealResult.Outcome.CLEARED, r.outcome)
        assertTrue(p.lines.any { it.contains("release") })
    }

    @Test
    fun every_step_writes_an_always_on_line() {
        val p = Ports().apply { clearedBy += "respawn" }
        MicOpHealRunner(p).run(false, false)
        assertTrue(p.lines.any { it.contains("release in place") && it.contains("session=7") })
        assertTrue(p.lines.any { it.contains("respawn") && it.contains("after 1200 ms") })
        assertTrue(p.lines.any { it.contains("clear") })
        assertNull(null)
    }

    // BabApps #414: no op is running, but a capture is still registered.

    @Test
    fun a_registered_capture_with_no_op_is_cleared_by_the_in_place_release_and_nothing_is_ended() {
        val p = Ports().apply { cleared = true; strays = 1; clearedBy += "release" }
        val r = MicOpHealRunner(p).run(shizuku = false, canRelaunch = false)
        assertEquals(HealResult.Outcome.CLEARED, r.outcome)
        assertEquals(Step.RELEASE_IN_PLACE, r.clearedBy)
        assertFalse(r.replacedProcess)
        assertFalse(r.respawnAttempted)
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun an_empty_op_list_is_not_clear_while_a_capture_is_still_registered() {
        val p = Ports().apply { cleared = true; strays = 1; respawnOutcome = RespawnOutcome(RespawnOutcome.Kind.REFUSED, MicHealText.answer("refused: the nonce is not valid")) }
        val r = MicOpHealRunner(p).run(shizuku = false, canRelaunch = false)
        assertEquals(HealResult.Outcome.FAILED, r.outcome)
        assertEquals(FailureKind.SUCCESSOR_DID_NOT_START, r.failure)
        assertEquals(listOf("release", "respawn"), steps(p))
    }

    @Test
    fun a_registered_capture_that_a_call_interrupts_is_left_alone() {
        val p = Ports().apply { cleared = true; strays = 1; callActiveAfterCalls = 0 }
        val r = MicOpHealRunner(p).run(shizuku = false, canRelaunch = false)
        assertEquals(HealResult.Outcome.CALL_STARTED, r.outcome)
        assertEquals(emptyList<String>(), steps(p))
    }

    // Review of BabApps #414: a stray no op backs never ends a process.

    private fun strayRun(p: Ports, shizuku: Boolean) = MicOpHealRunner(p).run(shizuku = shizuku, canRelaunch = shizuku, strayOnly = true)

    @Test
    fun a_stray_that_survives_the_release_does_not_respawn_the_standalone_recorder() {
        val p = Ports().apply { cleared = true; strays = 1 }
        val r = strayRun(p, shizuku = false)
        assertEquals(HealResult.Outcome.FAILED, r.outcome)
        assertEquals(FailureKind.STRAYS_REMAIN, r.failure)
        assertFalse(r.replacedProcess)
        assertFalse(r.respawnAttempted)
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun a_stray_that_survives_the_release_does_not_replace_the_shizuku_user_service() {
        val p = Ports().apply { cleared = true; strays = 1 }
        val r = strayRun(p, shizuku = true)
        assertEquals(FailureKind.STRAYS_REMAIN, r.failure)
        assertFalse(r.replacedProcess)
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun a_stray_that_persists_across_three_call_ends_is_never_replaced() {
        val p = Ports().apply { cleared = true; strays = 1 }
        repeat(3) { assertEquals(FailureKind.STRAYS_REMAIN, strayRun(p, shizuku = true).failure) }
        assertEquals(listOf("release", "release", "release"), steps(p))
    }

    @Test
    fun a_stray_run_whose_release_cannot_even_be_asked_still_ends_without_a_replace() {
        val p = Ports().apply { cleared = true; strays = 1; release = null }
        val r = strayRun(p, shizuku = false)
        assertEquals(FailureKind.STRAYS_REMAIN, r.failure)
        assertEquals(listOf("release"), steps(p))
    }

    @Test
    fun an_app_capture_that_cannot_be_stopped_is_a_stray_failure_not_the_indicator_message() {
        val p = Ports().apply { cleared = true; strays = 1; appCaptureStillRunning = true }
        val r = strayRun(p, shizuku = false)
        assertEquals(FailureKind.STRAYS_REMAIN, r.failure)
        assertEquals(emptyList<String>(), steps(p))
    }

    @Test
    fun a_stray_that_the_release_frees_is_cleared_in_one_step() {
        val p = Ports().apply { cleared = true; strays = 1; clearedBy += "release" }
        val r = strayRun(p, shizuku = true)
        assertEquals(HealResult.Outcome.CLEARED, r.outcome)
        assertEquals(listOf("release"), steps(p))
    }
}
