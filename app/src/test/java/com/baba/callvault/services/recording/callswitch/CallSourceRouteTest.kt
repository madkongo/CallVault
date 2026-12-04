/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.services.recording.callswitch.RouteAction.DECLARE
import com.baba.callvault.services.recording.callswitch.RouteAction.PROBE
import com.baba.callvault.services.recording.callswitch.RouteAction.STAY
import com.baba.callvault.services.recording.callswitch.RouteAction.SWITCH_SINK
import com.baba.callvault.services.recording.callswitch.RouteAction.SWITCH_VC_FAR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** G02-D3 (#393, slice d): every reason of the pure decision, both directions, the cap, the back-off, the declared failures. */
class CallSourceRouteTest {

    private val s0 = RouteState()

    /** A call that is ready to switch forward: a Wi-Fi call, IN_COMMUNICATION, the far side lost 4 s, probe heard, nothing else in the way. */
    private fun i(
        now: Long = 100_000, managed: CallRead = CallRead.UP, mode: ModeKind = ModeKind.IN_COMMUNICATION, epoch: Int = 1, inCallFirst: Boolean = true,
        player: Boolean = false, held: Boolean = false, mix: MixAnswer = MixAnswer.READY, engine: Boolean = true, near: NearKnowledge = NearKnowledge.MAP_LEARNED,
        vcRun: Long = 4_000, sinkRun: Long = 0, vcSound: Boolean = false, probe: ProbeState = ProbeState.HEARD, flip: Boolean = false, foreign: Boolean = false, nearRun: Long = 0,
    ) = RouteInputs(now, managed, mode, epoch, inCallFirst, player, held, mix, engine, near, vcRun, sinkRun, vcSound, probe, flip, foreign, nearRunMs = nearRun)

    private fun fwd(s: RouteState = s0, x: RouteInputs) = CallSourceRoute.decide(s, x)

    // ---- forward: every reason, in the order of the design ----

    @Test fun `a lost far side in IN_COMMUNICATION with everything in place switches to the sink`() {
        assertEquals(RouteDecision(SWITCH_SINK, RouteReason.FAR_LOST_SWITCH), fwd(x = i()))
    }

    @Test fun `the mode alone never switches`() {
        assertEquals(RouteReason.FAR_NOT_LOST, fwd(x = i(vcRun = 0)).reason)
        assertEquals(STAY, fwd(x = i(vcRun = 2_999)).action)
    }

    @Test fun `each forward guard stays with its own reason`() {
        val cases = listOf(
            i(managed = CallRead.DOWN) to RouteReason.NOT_MANAGED, i(managed = CallRead.UNKNOWN) to RouteReason.NOT_MANAGED,
            i(mode = ModeKind.IN_CALL) to RouteReason.MODE_POINTS_HERE, i(mode = ModeKind.UNKNOWN) to RouteReason.MODE_UNKNOWN,
            i(inCallFirst = false, player = false) to RouteReason.NO_IN_CALL_BEFORE,
            i(held = true) to RouteReason.APP_CALL_HELD,
            i(mix = MixAnswer.NOT_ARMED) to RouteReason.MIX_NOT_ARMED, i(mix = MixAnswer.TOO_LATE) to RouteReason.MIX_TOO_LATE,
            i(mix = MixAnswer.UNAVAILABLE) to RouteReason.MIX_UNAVAILABLE, i(mix = MixAnswer.RECORDER_OLD) to RouteReason.RECORDER_OLD,
            i(mix = MixAnswer.USER_OFF) to RouteReason.USER_OFF, i(mix = MixAnswer.UNKNOWN) to RouteReason.MIX_UNKNOWN,
            i(engine = false) to RouteReason.ENGINE_CANNOT_SWITCH,
            i(near = NearKnowledge.RUNS_UNSUPPORTED) to RouteReason.ROUTE_RUNS_UNSUPPORTED, i(near = NearKnowledge.MIXED_OR_MONO) to RouteReason.ROUTE_FAR_UNPROVABLE,
            i(near = NearKnowledge.NEAR_LOST) to RouteReason.NEAR_LOST, i(near = NearKnowledge.UNSURE) to RouteReason.NEAR_TEST_UNSURE, i(near = NearKnowledge.UNKNOWN) to RouteReason.NEAR_TEST_UNSURE,
            i(probe = ProbeState.SILENT) to RouteReason.PROBE_SILENT, i(probe = ProbeState.UNAVAILABLE) to RouteReason.PROBE_UNAVAILABLE,
            i(probe = ProbeState.APP_VC_PLAYER) to RouteReason.APP_VC_PLAYER, i(probe = ProbeState.UNSAFE) to RouteReason.PROBE_UNSAFE,
        )
        for ((input, reason) in cases) { val d = fwd(x = input); assertEquals("$reason", STAY, d.action); assertEquals(reason, d.reason) }
    }

    @Test fun `a voice comm player stands in for IN_CALL seen first (HIGH-2)`() {
        assertEquals(SWITCH_SINK, fwd(x = i(inCallFirst = false, player = true)).action)
    }

    @Test fun `a probe that has not run is asked for, up to MAX_PROBES`() {
        assertEquals(RouteDecision(PROBE, RouteReason.PROBE_NEEDED), fwd(x = i(probe = ProbeState.NOT_RUN)))
        val spent = s0.copy(probesUsed = SwitchThresholds.MAX_PROBES)
        assertEquals(RouteReason.MAX_PROBES, fwd(spent, i(probe = ProbeState.NOT_RUN)).reason)
    }

    @Test fun `an unknown near channel needs the probe for the near test, and a near test with no answer yet does not switch`() {
        assertEquals(PROBE, fwd(x = i(near = NearKnowledge.NEAR_TEST_NEEDED, probe = ProbeState.NOT_RUN)).action)
        assertEquals(RouteReason.NEAR_TEST_UNSURE, fwd(x = i(near = NearKnowledge.NEAR_TEST_NEEDED, probe = ProbeState.HEARD)).reason)
        assertEquals(SWITCH_SINK, fwd(x = i(near = NearKnowledge.INFERRED_NEAR)).action)
    }

    @Test fun `the learned route skips the run wait but the probe still runs`() {
        assertEquals(RouteDecision(PROBE, RouteReason.PROBE_NEEDED), fwd(x = i(vcRun = 0, flip = true, probe = ProbeState.NOT_RUN)))
        assertEquals(RouteReason.LEARNED_FLIP, fwd(x = i(vcRun = 0, flip = true)).reason)
    }

    // ---- the cap, the back-off, L2 and L3 ----

    @Test fun `a forward switch needs two switches left so the swap back stays free (L3)`() {
        assertEquals(SWITCH_SINK, fwd(s0.copy(switchesUsed = SwitchThresholds.MAX_SWITCHES - 2), i()).action)
        assertEquals(RouteReason.CAP_SPENT, fwd(s0.copy(switchesUsed = SwitchThresholds.MAX_SWITCHES - 1), i()).reason)
    }

    @Test fun `the back-off of 10 s holds a second switch`() {
        val s = s0.copy(switchesUsed = 2, lastSwitchAtMs = 95_000)
        assertEquals(RouteReason.BACKOFF, fwd(s, i(now = 100_000)).reason)
        assertEquals(SWITCH_SINK, fwd(s, i(now = 105_001)).action)
    }

    @Test fun `after a forward gate fail there is no forward switch until the mode changes (L2)`() {
        val failed = s0.afterForwardGateFail(modeEpoch = 1, nowMs = 50_000)
        assertEquals(FarChoice.VC_FAR, failed.far)
        assertEquals(RouteReason.FAIL_SAME_MODE, fwd(failed, i(epoch = 1, now = 90_000)).reason)
        assertEquals("the mode changed: forward is open again", SWITCH_SINK, fwd(failed, i(epoch = 2, now = 90_000)).action)
        assertEquals("the failed switch spent the cap", 1, failed.switchesUsed)
    }

    // ---- declared failures (§3.1) ----

    @Test fun `a guard that blocks every switch declares LOST_SIDE_NO_ROUTE with the guard at 20 s`() {
        val d = fwd(x = i(mix = MixAnswer.NOT_ARMED, vcRun = 20_000))
        assertEquals(RouteDecision(DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.MIX_NOT_ARMED), d)
        assertEquals(STAY, fwd(x = i(mix = MixAnswer.NOT_ARMED, vcRun = 19_999)).action)
    }

    @Test fun `a silent probe is declared at 20 s as PROBE_SILENT, loud`() {
        assertEquals(RouteDecision(DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.PROBE_SILENT), fwd(x = i(probe = ProbeState.SILENT, vcRun = 20_000)))
    }

    @Test fun `a spent cap with the far side still at zero is declared CAP_SPENT_FAR_ZERO`() {
        assertEquals(RouteReason.CAP_SPENT_FAR_ZERO, fwd(s0.copy(switchesUsed = 5), i(vcRun = 20_000)).reason)
    }

    @Test fun `back on the voice call far side with that also lost is declared SWITCH_NO_FAR_SIDE`() {
        val back = s0.copy(switchesUsed = 2, lastSwitchAtMs = 10_000)
        assertEquals(RouteReason.SWITCH_NO_FAR_SIDE, fwd(back, i(vcRun = 20_000, mix = MixAnswer.NOT_ARMED)).reason)
    }

    @Test fun `a near only loss is not declared here (#416 judges it)`() {
        assertEquals(STAY, fwd(x = i(near = NearKnowledge.NEAR_LOST, vcRun = 40_000)).action)
    }

    @Test fun `the back-off alone never declares`() {
        val s = s0.copy(switchesUsed = 2, lastSwitchAtMs = 99_000)
        assertEquals(STAY, fwd(s, i(now = 100_000, vcRun = 25_000)).action)
    }

    @Test fun `a decision that throws counts toward the declaration and declares DECIDE_ERROR at 20 s`() {
        val boom = { _: RouteState, _: RouteInputs -> throw IllegalStateException("x") }
        var s = s0
        var last: RouteDecision? = null
        repeat(19) { val (d, n) = CallSourceRoute.decideSafely(s, i(), 1_000, boom); s = n; last = d }
        assertEquals(STAY, last!!.action)
        val (d, _) = CallSourceRoute.decideSafely(s, i(), 1_000, boom)
        assertEquals(RouteDecision(DECLARE, RouteReason.DECIDE_ERROR), d)
        val (ok, reset) = CallSourceRoute.decideSafely(s, i(), 1_000)
        assertEquals(SWITCH_SINK, ok.action); assertEquals(0L, reset.decideErrorMs)
    }

    // ---- back: SINK -> VC_FAR ----

    private val onSink = s0.copy(far = FarChoice.SINK, switchesUsed = 1, lastSwitchAtMs = 10_000)

    @Test fun `back (a) IN_CALL and the sink far lost 3 s, with sound on the voice call far side, swaps back`() {
        val d = CallSourceRoute.decide(onSink, i(mode = ModeKind.IN_CALL, sinkRun = 3_000, vcSound = true, vcRun = 0))
        assertEquals(RouteDecision(SWITCH_VC_FAR, RouteReason.BACK_MODE_IN_CALL), d)
    }

    @Test fun `back (a) without sound on the voice call side waits, and (b) declares CHOSEN_FAR_LOST at 20 s`() {
        assertEquals(STAY, CallSourceRoute.decide(onSink, i(mode = ModeKind.IN_CALL, sinkRun = 5_000, vcSound = false)).action)
        assertEquals(RouteDecision(DECLARE, RouteReason.CHOSEN_FAR_LOST), CallSourceRoute.decide(onSink, i(sinkRun = 20_000, vcSound = false)))
    }

    @Test fun `back (b) under IN_COMMUNICATION at 20 s swaps back when the voice call far side has sound`() {
        assertEquals(RouteDecision(SWITCH_VC_FAR, RouteReason.BACK_CHOSEN_FAR_LOST), CallSourceRoute.decide(onSink, i(sinkRun = 20_000, vcSound = true)))
        assertEquals("a shorter loss under IN_COMMUNICATION waits", STAY, CallSourceRoute.decide(onSink, i(sinkRun = 15_000, vcSound = true)).action)
    }

    @Test fun `back (c) a foreign player swaps back at once, ignoring the back-off and the cap`() {
        val spent = onSink.copy(switchesUsed = 6, lastSwitchAtMs = 99_990)
        assertEquals(RouteDecision(SWITCH_VC_FAR, RouteReason.BACK_FOREIGN_PLAYER), CallSourceRoute.decide(spent, i(now = 100_000, foreign = true, vcSound = true)))
    }

    @Test fun `back (c) with silence on the voice call far side is declared APP_VC_PLAYER with zeros`() {
        val d = CallSourceRoute.decide(onSink, i(foreign = true, vcSound = false))
        assertEquals(RouteDecision(DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.APP_VC_PLAYER), d)
    }

    @Test fun `the swap back may use the last switch, and a spent cap at 20 s is declared`() {
        assertEquals(SWITCH_VC_FAR, CallSourceRoute.decide(onSink.copy(switchesUsed = 5), i(sinkRun = 20_000, vcSound = true)).action)
        assertEquals(RouteReason.CAP_SPENT_FAR_ZERO, CallSourceRoute.decide(onSink.copy(switchesUsed = 6), i(sinkRun = 20_000, vcSound = true)).reason)
    }

    @Test fun `back holds for the back-off when the switch was just made`() {
        val s = onSink.copy(lastSwitchAtMs = 99_000)
        assertEquals(RouteReason.BACKOFF, CallSourceRoute.decide(s, i(now = 100_000, mode = ModeKind.IN_CALL, sinkRun = 4_000, vcSound = true)).reason)
    }

    // ---- exhaustive walk and the maker ----

    // r5 H1: this walk used to REQUIRE a declaration under IN_CALL (MODE_POINTS_HERE was missing from the allowed stays), which pinned the false failure on an ordinary carrier call.
    @Test fun `IN_CALL and an unread managed call never declare a Wi-Fi-call failure on their own, an unreadable mode still does`() {
        assertEquals(RouteDecision(STAY, RouteReason.MODE_POINTS_HERE), fwd(x = i(mode = ModeKind.IN_CALL, vcRun = 25_000)))
        assertEquals(RouteDecision(STAY, RouteReason.MODE_POINTS_HERE), fwd(x = i(mode = ModeKind.NOT_A_CALL, vcRun = 25_000)))
        assertEquals(RouteDecision(STAY, RouteReason.NOT_MANAGED), fwd(x = i(managed = CallRead.DOWN, vcRun = 25_000)))
        assertEquals(RouteDecision(STAY, RouteReason.NOT_MANAGED), fwd(x = i(managed = CallRead.UNKNOWN, vcRun = 25_000)))
        assertEquals(RouteDecision(DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.MODE_UNKNOWN), fwd(x = i(mode = ModeKind.UNKNOWN, vcRun = 25_000)))
    }

    // r5 M3: NO_SIDE_NO_MIC was never decided, so a call with neither side was told "only your side".
    @Test fun `a lost far side with the user's side gone too is declared NO_SIDE_NO_MIC, and with the user's side there it is the one-sided failure`() {
        val both = fwd(x = i(probe = ProbeState.SILENT, vcRun = 20_000, nearRun = 20_000))
        assertEquals(RouteDecision(DECLARE, RouteReason.NO_SIDE_NO_MIC, RouteReason.PROBE_SILENT), both)
        val oneSided = fwd(x = i(probe = ProbeState.SILENT, vcRun = 20_000, nearRun = 0))
        assertEquals(RouteDecision(DECLARE, RouteReason.LOST_SIDE_NO_ROUTE, RouteReason.PROBE_SILENT), oneSided)
        assertEquals("under 20 s of both zero nothing is declared yet", STAY, fwd(x = i(probe = ProbeState.SILENT, vcRun = 19_000, nearRun = 19_000)).action)
    }

    @Test fun `no state of a lost far side exits without a switch, a declaration or a stay that still counts`() {
        var checked = 0
        for (far in FarChoice.values()) for (mode in ModeKind.values()) for (mix in MixAnswer.values()) for (probe in ProbeState.values()) for (near in NearKnowledge.values())
            for (run in listOf(0L, 3_000L, 20_000L)) for (sound in listOf(true, false)) {
                val s = s0.copy(far = far)
                val d = CallSourceRoute.decide(s, i(mode = mode, mix = mix, probe = probe, near = near, vcRun = run, sinkRun = run, vcSound = sound))
                checked++
                // a loss of the full declaration time on the chosen source never stays silent forever without a way out: the reason is typed
                if (run >= SwitchThresholds.DECLARE_MS && d.action == STAY) {
                    assertTrue("$far $mode $mix $probe $near stays at DECLARE_MS with ${d.reason}", d.reason in setOf(RouteReason.BACKOFF, RouteReason.NEAR_LOST, RouteReason.BACK_WAITING, RouteReason.NOT_MANAGED, RouteReason.MODE_POINTS_HERE, RouteReason.ENGINE_CANNOT_SWITCH, RouteReason.CAP_SPENT, RouteReason.FAR_NOT_LOST, RouteReason.ROUTE_FAR_UNPROVABLE))
                }
            }
        assertTrue(checked > 1000)
    }

    @Test fun `the route code reads no maker`() {
        val dir = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val route = File(dir, "com/baba/callvault/services/recording/callswitch/CallSourceRoute.kt").readText()
        assertFalse(route.contains("Build.")); assertFalse(route.contains("MANUFACTURER")); assertFalse(route.contains("isSamsung"))
    }
}
