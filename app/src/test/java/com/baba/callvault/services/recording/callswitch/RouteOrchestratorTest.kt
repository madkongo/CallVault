/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 (BabApps #393): the orchestration through the real pure decision, with a fake world that records the ORDER of everything it is asked. */
class RouteOrchestratorTest {
    private class World : RoutePorts {
        var now = 0L
        val calls = ArrayList<String>()
        var inputs: (RouteState, ProbeState) -> RouteInputs = { _, _ -> base(0) }
        var probeAnswer = ProbeState.HEARD
        var switchAnswer = SwitchResult.OK
        var inputsThrow = false
        override fun nowMs() = now
        override fun readInputs(state: RouteState, probe: ProbeState): RouteInputs { if (inputsThrow) throw IllegalStateException("x"); return inputs(state, probe).copy(nowMs = now) }
        override fun probe(): ProbeState { calls += "probe"; return probeAnswer }
        override fun switchTo(far: FarChoice): SwitchResult { calls += "switch:$far"; return switchAnswer }
        override fun closeCandidate() { calls += "close" }
        override fun declare(decision: RouteDecision, lostMs: Long, switches: Int) { calls += "declare:${decision.reason}/${decision.blockedBy}" }
        override fun logStay(decision: RouteDecision) { calls += "stay:${decision.reason}" }
        override fun logSwitched(to: FarChoice, decision: RouteDecision, used: Int) { calls += "switched:$to:$used" }
    }

    companion object {
        fun base(vcFarRunMs: Long, mode: ModeKind = ModeKind.IN_COMMUNICATION, sinkRun: Long = 0, vcSound: Boolean = false, near: NearKnowledge = NearKnowledge.MAP_LEARNED) = RouteInputs(
            nowMs = 0, managedCall = CallRead.UP, mode = mode, modeEpoch = 1, inCallSeenFirst = true, voiceCommPlayerExists = true, appCallHeld = false,
            mix = MixAnswer.READY, engineCanSwitch = true, near = near, vcFarRunMs = vcFarRunMs, sinkFarRunMs = sinkRun, vcFarHasRecentSound = vcSound, probe = ProbeState.NOT_RUN,
        )
    }

    @Test fun `a lost far under IN_COMMUNICATION probes, then switches to the sink, once`() {
        val w = World(); val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(4_000).copy(probe = p) }
        o.tick(); o.tick()
        assertEquals(listOf("probe", "switch:SINK", "switched:SINK:1"), w.calls)
        assertEquals(FarChoice.SINK, o.state.far)
    }

    @Test fun `a probe that hears nothing does not switch and a far lost for the declaration time is declared with the sink closed first`() {
        val w = World(); w.probeAnswer = ProbeState.SILENT
        val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(21_000).copy(probe = p) }
        o.tick(); w.now += 1_000; o.tick()
        val last = w.calls.last()
        assertTrue(last, last.startsWith("declare:LOST_SIDE_NO_ROUTE/PROBE_SILENT"))
        val declareAt = w.calls.indexOfFirst { it.startsWith("declare") }
        assertEquals("the sink is closed BEFORE the notice", "close", w.calls[declareAt - 1])
        assertTrue("no switch happened", w.calls.none { it.startsWith("switch:") })
    }

    @Test fun `a failure is declared once, not on every tick`() {
        val w = World(); w.probeAnswer = ProbeState.SILENT
        val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(25_000).copy(probe = p) }
        repeat(6) { w.now += 1_000; o.tick() }
        assertEquals(1, w.calls.count { it.startsWith("declare") })
    }

    @Test fun `a chosen far lost for the declaration time while the VOICE_CALL far is silent is declared CHOSEN_FAR_LOST`() {
        val w = World(); val o = RouteOrchestrator(w, RouteState(far = FarChoice.SINK, switchesUsed = 1, lastSwitchAtMs = 0))
        w.inputs = { _, _ -> base(0, sinkRun = 21_000, vcSound = false) }
        w.now = 30_000; o.tick()
        assertEquals(listOf("close", "declare:CHOSEN_FAR_LOST/null"), w.calls)
    }

    @Test fun `a lost sink under IN_CALL with VOICE_CALL far alive swaps back, after the back-off`() {
        val w = World(); val o = RouteOrchestrator(w, RouteState(far = FarChoice.SINK, switchesUsed = 1, lastSwitchAtMs = 0))
        w.inputs = { _, _ -> base(0, mode = ModeKind.IN_CALL, sinkRun = 4_000, vcSound = true) }
        w.now = 5_000; o.tick()
        assertTrue("inside the back-off nothing switches: " + w.calls, w.calls.none { it.startsWith("switch:") })
        w.now = 12_000; o.tick()
        assertEquals("switch:VC_FAR", w.calls.first { it.startsWith("switch:") })
    }

    @Test fun `a foreign player seen while the sink is chosen goes back at once with no back-off`() {
        val w = World(); val o = RouteOrchestrator(w, RouteState(far = FarChoice.SINK, switchesUsed = 3, lastSwitchAtMs = 9_990))
        w.inputs = { _, _ -> base(0, vcSound = true).copy(foreignPlayerSeen = true) }
        w.now = 10_000; o.tick()
        assertEquals("switch:VC_FAR", w.calls.first { it.startsWith("switch:") })
        assertEquals(FarChoice.VC_FAR, o.state.far)
    }

    @Test fun `a refused switch leaves the far source as it was and is not counted as a switch`() {
        val w = World(); w.switchAnswer = SwitchResult.REFUSED
        val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(4_000).copy(probe = p) }
        o.tick(); o.tick()
        assertEquals(FarChoice.VC_FAR, o.state.far)
        assertEquals(0, o.state.switchesUsed)
    }

    @Test fun `a forward gate fail goes back, spends the cap and bars forward until the mode changes`() {
        val w = World(); val o = RouteOrchestrator(w, RouteState(far = FarChoice.SINK, switchesUsed = 1, lastSwitchAtMs = 0))
        w.now = 30_000
        o.onForwardGateFailed(modeEpoch = 1)
        assertEquals(listOf("close", "switch:VC_FAR"), w.calls)
        assertEquals(FarChoice.VC_FAR, o.state.far); assertEquals(2, o.state.switchesUsed); assertEquals(1, o.state.forwardBarredEpoch)
        w.inputs = { _, p -> base(4_000).copy(probe = p, modeEpoch = 1) }
        w.calls.clear(); w.now = 50_000
        o.tick(); o.tick()
        assertTrue("barred in the same mode epoch: " + w.calls, w.calls.none { it == "switch:SINK" })
    }

    @Test fun `unreadable inputs never switch and the throw counts toward the declaration`() {
        val w = World(); w.inputsThrow = true
        val o = RouteOrchestrator(w)
        for (t in 1..25) { w.now = t * 1_000L; o.tick() }
        assertTrue(w.calls.none { it.startsWith("switch:") || it == "probe" })
        assertTrue("declared DECIDE_ERROR after the declaration time: " + w.calls, w.calls.any { it.startsWith("declare:DECIDE_ERROR") })
    }

    // ---- r5 H3: a non-final answer is retried, an UNKNOWN switch is settled by the recorder's own CHECK ----

    @Test fun `a probe that fell in a silent stretch is asked again after the back-off and the call is then switched`() {
        val w = World(); w.probeAnswer = ProbeState.SILENT
        val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(4_000).copy(probe = p) }
        w.now = 0; o.tick()                                   // probe 1: silent
        w.probeAnswer = ProbeState.HEARD
        w.now = 1_000; o.tick(); w.now = 3_000; o.tick()      // inside the back-off: stays, asks nothing
        assertEquals("one probe so far: " + w.calls, 1, w.calls.count { it == "probe" })
        w.now = 5_000; o.tick()                               // back-off over: probe 2
        w.now = 6_000; o.tick()
        assertEquals(listOf("probe", "stay:PROBE_SILENT", "probe", "switch:SINK", "switched:SINK:1"), w.calls.filter { it != "close" })
        assertEquals(FarChoice.SINK, o.state.far)
    }

    @Test fun `an unavailable probe and a refused switch are retried, and the retries stop at MAX_PROBES`() {
        val w = World(); w.probeAnswer = ProbeState.HEARD; w.switchAnswer = SwitchResult.REFUSED
        val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(4_000).copy(probe = p) }
        for (t in 0..60) { w.now = t * 1_000L; o.tick() }
        val probes = w.calls.count { it == "probe" }
        assertEquals("exactly MAX_PROBES probes, then no more: " + w.calls, SwitchThresholds.MAX_PROBES, probes)
        assertTrue("a refused switch was asked for more than once: " + w.calls, w.calls.count { it.startsWith("switch:") } > 1)
    }

    @Test fun `a K1 whose answer came late is settled by the next CHECK that says far is the sink, and the working sink is never closed on the stale belief`() {
        val w = World(); w.switchAnswer = SwitchResult.UNKNOWN
        val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(4_000).copy(probe = p) }
        w.now = 0; o.tick(); w.now = 1_000; o.tick()          // probe, then the K1 switch answers UNKNOWN
        assertEquals(FarChoice.VC_FAR, o.state.far)
        w.inputs = { _, p -> base(4_000).copy(probe = p, recorderFar = FarChoice.SINK) }
        w.now = 2_000; o.tick()
        assertEquals("the route follows the recorder", FarChoice.SINK, o.state.far)
        w.calls.clear()
        for (t in 3..40) { w.now = t * 1_000L; o.tick() }
        assertTrue("no declared failure and no close of a working sink: " + w.calls, w.calls.none { it.startsWith("declare") || it == "close" })
    }

    @Test fun `a recorder still opening answers its old far first, and the UNKNOWN is still settled by a later CHECK`() {
        val w = World(); w.switchAnswer = SwitchResult.UNKNOWN
        val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(4_000).copy(probe = p, recorderFar = FarChoice.VC_FAR) }
        w.now = 0; o.tick(); w.now = 1_000; o.tick(); w.now = 2_000; o.tick()
        assertEquals(FarChoice.VC_FAR, o.state.far)
        w.inputs = { _, p -> base(4_000).copy(probe = p, recorderFar = FarChoice.SINK) }
        w.now = 3_000; o.tick()
        assertEquals(FarChoice.SINK, o.state.far)
    }

    @Test fun `an UNKNOWN switch is not settled by a CHECK that says the recorder is still on VOICE_CALL's far`() {
        val w = World(); w.switchAnswer = SwitchResult.UNKNOWN
        val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(4_000).copy(probe = p, recorderFar = FarChoice.VC_FAR) }
        w.now = 0; o.tick(); w.now = 1_000; o.tick(); w.now = 2_000; o.tick()
        assertEquals(FarChoice.VC_FAR, o.state.far)
        assertEquals(0, o.state.switchesUsed)
    }

    // ---- r5 M2: the call's end and an in-flight tick ----

    @Test fun `after the call has ended a tick tells nothing and changes nothing`() {
        val w = World(); w.probeAnswer = ProbeState.SILENT
        val o = RouteOrchestrator(w)
        w.inputs = { _, p -> base(25_000).copy(probe = p) }
        o.markEnded()
        repeat(5) { w.now += 1_000; o.tick() }
        assertTrue("nothing was asked, closed or declared after the end: " + w.calls, w.calls.isEmpty())
    }

    @Test fun `no port can stop the recording`() {
        // D3-3 by construction: the interface has no stop, end or release; a declared failure only closes the candidate and tells.
        val names = RoutePorts::class.java.methods.map { it.name.lowercase() }
        assertTrue(names.none { "stop" in it || "end" in it || "release" in it || "finish" in it })
    }
}
