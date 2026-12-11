/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.utils.safelog.SafeLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SuccessorHandoffTest {

    private val nonce = "0123456789abcdef0123456789abcdef"

    // ---- RecorderArgs ----
    @Test
    fun a_launcher_started_recorder_has_no_nonce() {
        assertEquals(RecorderArgs("/a.apk", "auth", null), RecorderArgs.parse(arrayOf("/a.apk", "auth")))
        assertEquals(RecorderArgs("/a.apk", RecorderBinderProvider.AUTHORITY, null), RecorderArgs.parse(arrayOf("/a.apk")))
    }

    @Test
    fun a_successor_carries_its_nonce_as_the_third_argument() {
        assertEquals(RecorderArgs("/a.apk", "auth", nonce), RecorderArgs.parse(arrayOf("/a.apk", "auth", nonce)))
    }

    @Test
    fun no_arguments_or_a_malformed_nonce_are_not_a_successor() {
        assertNull(RecorderArgs.parse(emptyArray()))
        val parsed = RecorderArgs.parse(arrayOf("/a.apk", "auth", "not hex; rm -rf"))
        assertNotNull("a malformed nonce still parses, without a nonce", parsed)
        assertNull(parsed!!.nonce)
    }

    // ---- spawn ----
    @Test
    fun a_successor_is_started_only_when_all_is_in_order() {
        assertNull(SuccessorSpawn.refusal(true, null, "/a.apk", "/a.apk", nonce))
    }

    @Test
    fun every_refusal_names_its_reason() {
        assertTrue(SuccessorSpawn.refusal(false, null, "/a.apk", "/a.apk", nonce)!!.contains("standalone"))
        assertTrue(SuccessorSpawn.refusal(true, "a recording is running", "/a.apk", "/a.apk", nonce)!!.contains("recording"))
        assertTrue(SuccessorSpawn.refusal(true, null, "/old.apk", "/new.apk", nonce)!!.contains("/old.apk"))
        assertTrue(SuccessorSpawn.refusal(true, null, "/a.apk", null, nonce)!!.contains("apk"))
        assertNotNull(SuccessorSpawn.refusal(true, null, "/a.apk", "/a.apk", "xyz"))
        assertNotNull(SuccessorSpawn.refusal(true, null, "/a.apk", "/a.apk", null))
    }

    @Test
    fun an_apk_mismatch_is_recognised_as_a_stale_recorder_and_nothing_else_is() {
        val stale = "refused: " + SuccessorSpawn.refusal(true, null, "/old.apk", "/new.apk", nonce)
        assertTrue(SuccessorSpawn.isStaleApkRefusal(stale))
        assertFalse(SuccessorSpawn.isStaleApkRefusal("refused: a recording is running"))
        assertFalse(SuccessorSpawn.isStaleApkRefusal("started from pid=1"))
        assertFalse(SuccessorSpawn.isStaleApkRefusal(null))
    }

    @Test
    fun the_command_is_the_launchers_pattern_with_values_passed_as_arguments_not_spliced_into_the_script() {
        val c = SuccessorSpawn.command("/data/app/x y/base.apk", "auth", nonce)
        assertEquals(listOf("setsid", "sh", "-c"), c.take(3))
        val script = c[3]
        assertTrue(script, script.contains("exec app_process / com.baba.callvault.server.RecorderServer"))
        assertTrue(script, script.contains(">/dev/null 2>&1 </dev/null"))
        assertFalse("the apk path is never spliced into the script", script.contains("base.apk"))
        assertFalse(script.contains(nonce))
        assertEquals(listOf("/data/app/x y/base.apk", "auth", nonce), c.drop(5))
        // The recorder parses these back to the same values.
        assertEquals(RecorderArgs("/data/app/x y/base.apk", "auth", nonce), RecorderArgs.parse(c.drop(5).toTypedArray()))
    }

    // ---- handshake ----
    @Test
    fun the_expected_nonce_is_consumed_once() {
        val h = RespawnHandshake { 1_000L }
        h.expect(nonce)
        assertTrue(h.consume(nonce))
        assertFalse("one time only", h.consume(nonce))
    }

    @Test
    fun a_wrong_missing_or_cancelled_nonce_is_not_accepted() {
        val h = RespawnHandshake { 1_000L }
        assertFalse(h.consume(nonce))
        h.expect(nonce)
        assertFalse(h.consume(null))
        assertFalse(h.consume("ffff" + nonce.drop(4)))
        assertTrue("a wrong try does not use it up", h.consume(nonce))
        h.expect(nonce); h.cancel()
        assertFalse(h.consume(nonce))
    }

    @Test
    fun an_old_expectation_expires() {
        var now = 0L
        val h = RespawnHandshake { now }
        h.expect(nonce)
        now = RespawnHandshake.EXPIRES_MS + 1
        assertFalse(h.consume(nonce))
    }

    // ---- arrival ordering ----
    @Test
    fun a_successor_kills_the_old_recorder_before_it_is_armed() {
        val order = mutableListOf<String>()
        val v = SuccessorArrival.handle(nonce, { order += "consume"; true }, { order += "busy?"; null }, { order += "kill" }, { order += "arm" }, { order += "refuse" })
        assertEquals(SuccessorArrival.Verdict.ACCEPTED, v)
        assertEquals(listOf("consume", "busy?", "kill", "arm"), order)
    }

    @Test
    fun a_successor_arriving_while_the_old_recorder_records_is_refused_and_nothing_is_killed() {
        val order = mutableListOf<String>()
        val v = SuccessorArrival.handle(nonce, { true }, { SuccessorArrival.RefuseWhy.RECORDING_RUNNING }, { order += "kill" }, { order += "arm" }, { order += "refuse" })
        assertEquals(SuccessorArrival.Verdict.REFUSED_BUSY, v)
        assertEquals(listOf("refuse"), order)
    }

    @Test
    fun a_binder_with_no_nonce_is_an_ordinary_delivery_and_kills_nothing() {
        val order = mutableListOf<String>()
        assertEquals(SuccessorArrival.Verdict.ORDINARY, SuccessorArrival.handle(null, { false }, { null }, { order += "kill" }, { order += "arm" }, { order += "refuse" }))
        assertEquals(listOf("arm"), order)
    }

    @Test
    fun a_binder_with_a_nonce_that_is_not_consumed_is_refused_never_armed() {
        // A late successor after the wait timed out, an app that restarted meanwhile, an update in between: never a second host.
        val order = mutableListOf<String>()
        assertEquals(SuccessorArrival.Verdict.REFUSED_NONCE, SuccessorArrival.handle("beef", { false }, { null }, { order += "kill" }, { order += "arm" }, { order += "refuse" }))
        assertEquals(listOf("refuse"), order)
    }

    @Test
    fun a_successor_the_app_did_not_take_exits() {
        assertTrue(SuccessorExit.mustExit(nonce, accepted = false))
        assertFalse(SuccessorExit.mustExit(nonce, accepted = true))
        assertFalse("an ordinary daemon has no nonce and never exits for this", SuccessorExit.mustExit(null, accepted = false))
    }

    @Test
    fun cancel_says_whether_it_withdrew_a_nonce_nobody_had_consumed() {
        val h = RespawnHandshake { 1_000L }
        assertFalse("nothing expected", h.cancel())
        h.expect(nonce)
        assertTrue(h.cancel())
        h.expect(nonce); h.consume(nonce)
        assertFalse("already consumed: the provider is mid-swap", h.cancel())
    }

    @Test
    fun after_a_timeout_a_late_successor_is_cleared_only_when_its_nonce_was_withdrawn() {
        val order = mutableListOf<String>()
        TimedOutCleanup.run({ order += "cancel"; true }, { order += "kill" }, { order += "await" }) { order += "log" }
        assertEquals(listOf("cancel", "kill", "log"), order)
    }

    @Test
    fun a_nonce_already_consumed_means_a_swap_is_running_so_nothing_is_killed_and_the_swap_is_waited_for() {
        val order = mutableListOf<String>()
        TimedOutCleanup.run({ order += "cancel"; false }, { order += "kill" }, { order += "await" }) { order += "log" }
        assertEquals(listOf("cancel", "await", "log"), order)
    }

    @Test
    fun a_failing_cancel_is_treated_as_not_withdrawn() {
        val order = mutableListOf<String>()
        TimedOutCleanup.run({ error("x") }, { order += "kill" }, { order += "await" }) { }
        assertEquals(listOf("await"), order)
    }

    @Test
    fun the_swap_is_flagged_from_the_moment_the_nonce_is_consumed_through_the_busy_check() {
        var during: Boolean? = null
        SuccessorArrival.handle(nonce, { true }, { during = SuccessorArrival.swapping; null }, {}, {}, {})
        assertEquals(true, during)
        assertFalse(SuccessorArrival.swapping)
        SuccessorArrival.handle(nonce, { true }, { SuccessorArrival.RefuseWhy.RECORDING_RUNNING }, {}, {}, {})
        assertFalse("also cleared on a refusal", SuccessorArrival.swapping)
    }

    @Test
    fun the_busy_check_runs_immediately_before_the_kill_and_names_why_it_refused() {
        val order = mutableListOf<String>()
        var reason: SuccessorArrival.RefuseWhy? = null
        val v = SuccessorArrival.handle(nonce, { order += "consume"; true }, { order += "busy?"; SuccessorArrival.RefuseWhy.CALL_SIGNAL_ACTIVE }, { order += "kill" }, { order += "arm" }, { reason = it })
        assertEquals(SuccessorArrival.Verdict.REFUSED_BUSY, v)
        assertEquals(listOf("consume", "busy?"), order)
        assertEquals(SuccessorArrival.RefuseWhy.CALL_SIGNAL_ACTIVE, reason)
        assertEquals("a call signal is active (ring, audio mode, telecom or an app call)", SafeLine.of(reason!!.word).render())
    }

    @Test
    fun only_a_recording_makes_the_recorder_busy() {
        // A held handoff record or a VoIP session slot outlives its call (the leak itself), so the daemon cannot tell live
        // from finished; the app does, from the call signals it checks before step A and before the kill.
        assertNull(RecorderBusy.reason(false))
        assertTrue(RecorderBusy.reason(true)!!.contains("recording"))
    }

    @Test
    fun the_debug_variant_arms_before_it_kills_and_production_kills_before_it_arms() {
        val order = mutableListOf<String>()
        SuccessorArrival.handle(nonce, { true }, { null }, { order += "kill" }, { order += "arm" }, {}, armFirst = true)
        assertEquals(listOf("arm", "kill"), order)
        order.clear()
        SuccessorArrival.handle(nonce, { true }, { null }, { order += "kill" }, { order += "arm" }, {})
        assertEquals(listOf("kill", "arm"), order)
    }

    @Test
    fun the_arm_first_request_is_ignored_in_a_release_build() {
        assertFalse(ArmFirst.effective(isDebugBuild = false, requested = true))
        assertTrue(ArmFirst.effective(isDebugBuild = true, requested = true))
        assertFalse(ArmFirst.effective(isDebugBuild = true, requested = false))
    }

    @Test
    fun a_failing_kill_still_arms_the_successor() {
        val order = mutableListOf<String>()
        SuccessorArrival.handle(nonce, { true }, { null }, { error("pgrep failed") }, { order += "arm" }, { order += "refuse" })
        assertEquals(listOf("arm"), order)
    }

    @Test
    fun the_swap_is_flagged_from_before_the_kill_until_after_the_arming() {
        var during = mutableListOf<Boolean>()
        assertFalse(SuccessorArrival.swapping)
        SuccessorArrival.handle(nonce, { true }, { null }, { during += SuccessorArrival.swapping }, { during += SuccessorArrival.swapping }, {})
        assertEquals(listOf(true, true), during)
        assertFalse(SuccessorArrival.swapping)
    }

    @Test
    fun the_swap_flag_is_cleared_even_when_arming_throws() {
        runCatching { SuccessorArrival.handle(nonce, { true }, { null }, {}, { error("boom") }, {}) }
        assertFalse(SuccessorArrival.swapping)
    }

    // ---- wait ----
    @Test
    fun the_wait_returns_the_elapsed_time_when_the_successor_arrives() {
        var t = 0L
        val ms = SuccessorWait.await(10_000, 250, { t }, { t += it }, { t >= 1_000 })
        assertEquals(1_000L, ms)
    }

    @Test
    fun the_wait_gives_up_at_the_timeout() {
        var t = 0L
        assertNull(SuccessorWait.await(10_000, 250, { t }, { t += it }, { false }))
        assertTrue(t in 10_000..10_250)
    }

    @Test
    fun an_arrival_at_the_last_moment_still_counts() {
        var t = 0L
        assertEquals(10_000L, SuccessorWait.await(10_000, 250, { t }, { t += it }, { t >= 10_000 }))
    }

    @Test
    fun an_armed_successor_that_dies_soon_after_is_recognised_once() {
        var now = 0L
        val w = ArmedSuccessorWatch { now }
        val b = Any()
        w.armed(b)
        now = 5_000
        assertTrue(w.diedSoonAfterArm(b))
        assertFalse("only once", w.diedSoonAfterArm(b))
    }

    @Test
    fun a_late_death_or_another_binder_is_not_the_armed_successor() {
        var now = 0L
        val w = ArmedSuccessorWatch { now }
        val b = Any()
        w.armed(b)
        assertFalse(w.diedSoonAfterArm(Any()))
        now = ArmedSuccessorWatch.WINDOW_MS + 1
        assertFalse(w.diedSoonAfterArm(b))
    }
}
