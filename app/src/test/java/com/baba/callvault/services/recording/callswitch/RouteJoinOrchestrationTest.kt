/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.utils.safelog.SafeLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D3 round 4 (BabApps #393): what the route does with the far-only gate verdict a takeover tells it, and how it ends a call (the recorder's lines, the source spans, the
 * end verdict and the one summary), through the real decision and a fake world that records the order of everything it is asked.
 */
class RouteJoinOrchestrationTest {
    private class World : RoutePorts {
        var now = 0L
        val calls = ArrayList<String>()
        val said = ArrayList<String>()
        var published: List<SourceSpan>? = null
        var inputs: (RouteState, ProbeState) -> RouteInputs = { _, _ -> RouteOrchestratorTest.base(0).copy(nearChannel = 1) }
        override fun nowMs() = now
        override fun readInputs(state: RouteState, probe: ProbeState): RouteInputs = inputs(state, probe).copy(nowMs = now)
        override fun probe(): ProbeState { calls += "probe"; return ProbeState.HEARD }
        override fun switchTo(far: FarChoice): SwitchResult { calls += "switch:$far"; return SwitchResult.OK }
        override fun closeCandidate() { calls += "close" }
        override fun declare(decision: RouteDecision, lostMs: Long, switches: Int) { calls += "declare:${decision.reason}" }
        override fun logStay(decision: RouteDecision) {}
        override fun logSwitched(to: FarChoice, decision: RouteDecision, used: Int) { calls += "switched:$to:$used" }
        override fun logLines(lines: List<SafeLine>) { said += lines.map { it.render() }; calls += "lines:${lines.size}" }
        override fun logSpans(spans: List<SourceSpan>, verdict: SegmentVerdict) { calls += "spans:${spans.size}:${verdict.javaClass.simpleName}" }
        override fun publishSources(spans: List<SourceSpan>) { published = spans }
        override fun logSummary(summary: CallSummary) { said += CallSwitchLog.summary(summary).render() }
    }

    private fun switchedWorld(): Pair<World, RouteOrchestrator> {
        val w = World(); val o = RouteOrchestrator(w)
        w.inputs = { s, p -> RouteOrchestratorTest.base(if (s.far == FarChoice.VC_FAR) 4_000 else 0, sinkRun = 0, vcSound = true).copy(probe = p, nearChannel = 1) }
        w.now = 1_000; o.tick(); w.now = 2_000; o.tick() // probe, then the switch
        assertEquals(FarChoice.SINK, o.state.far)
        return w to o
    }

    @Test fun `a far-only gate that failed after the swap sends the call back to VOICE_CALL's far on the next tick and bars the forward switch`() {
        val (w, o) = switchedWorld()
        w.calls.clear()
        o.noteForwardGateFailed()
        w.now = 3_000
        w.inputs = { _, p -> RouteOrchestratorTest.base(4_000, vcSound = true).copy(probe = p, nearChannel = 1) }
        o.tick()
        assertEquals("the sink is closed, then the far goes back, before the decision of that tick", listOf("close", "switch:VC_FAR"), w.calls.take(2))
        assertEquals(FarChoice.VC_FAR, o.state.far)
        assertEquals("forward is barred in the same mode", 1, o.state.forwardBarredEpoch)
        w.now = 30_000; o.tick(); o.tick()
        assertTrue("no second forward switch in this mode: ${w.calls}", w.calls.count { it == "switch:SINK" } == 0)
    }

    @Test fun `a gate failure told while the far is already VOICE_CALL's changes nothing`() {
        val w = World(); val o = RouteOrchestrator(w)
        o.noteForwardGateFailed()
        w.now = 1_000; o.tick()
        assertTrue(w.calls.toString(), w.calls.none { it == "close" || it.startsWith("switch:") })
        assertEquals(null, o.state.forwardBarredEpoch)
    }

    @Test fun `a call that switched ends with the recorder's lines, its spans, the verdict, then the one summary naming the largest offset`() {
        val (w, o) = switchedWorld()
        w.now = 9_000
        w.inputs = { _, p -> RouteOrchestratorTest.base(0, sinkRun = 0, vcSound = true).copy(probe = p, nearChannel = 1) }
        o.tick()
        w.calls.clear(); w.said.clear()
        val recorder = listOf(CallSwitchLog.compositeOffset(SideSource.VC_CH1, SideSource.SINK, 40, 0.0, 10, 10))
        o.finish(recorder, 40)
        assertEquals(listOf("lines:1", "spans:2:Ok"), w.calls)
        assertEquals(2, w.published?.size)
        assertEquals(SideSource.VC_CH1, w.published!![0].near)
        assertEquals("near is on the channel the map said, far is the other, then the sink", listOf(SideSource.VC_CH0, SideSource.SINK), w.published!!.map { it.far })
        val summary = w.said.last()
        assertTrue(summary, summary.contains("segments=2") && summary.contains("swaps=1") && summary.contains("maxoffset=40ms") && summary.contains("verdict=OK"))
    }

    @Test fun `a call that never switched publishes no spans and says its verdict is unknown, never OK`() {
        val w = World(); val o = RouteOrchestrator(w)
        w.now = 1_000; o.tick(); w.now = 5_000; o.tick()
        w.calls.clear(); w.said.clear()
        o.finish()
        assertEquals(null, w.published)
        assertTrue(w.calls.toString(), w.calls.none { it.startsWith("spans") })
        assertTrue(w.said.last(), w.said.last().contains("verdict=UNKNOWN") && w.said.last().contains("segments=1"))
    }

    @Test fun `a span whose far side stayed at zero for the declaration time fails the verdict, whatever the other span heard`() {
        val (w, o) = switchedWorld()
        w.inputs = { _, p -> RouteOrchestratorTest.base(0, sinkRun = 21_000, vcSound = true).copy(probe = p, nearChannel = 1) }
        w.now = 4_000; o.tick()
        w.calls.clear(); w.said.clear()
        o.finish()
        assertTrue(w.calls.toString(), w.calls.any { it.startsWith("spans") && it.endsWith("Failed") })
        assertTrue(w.said.last(), w.said.last().contains("verdict=FAILED"))
    }
}
