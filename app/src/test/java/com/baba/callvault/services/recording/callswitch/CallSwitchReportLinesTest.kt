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

/** G02-D3 (BabApps #393, owner decision 2026-12-03): a tester's debug report answers the V-rows. These are the lines, and the one summary line of a call. */
class CallSwitchReportLinesTest {
    @Test fun `the call start line carries the gate flag, the level and the voice network class`() {
        val l = CallSwitchLog.callStart(true, 4, CallSwitchLog.VoiceNet.IWLAN).render()
        assertTrue(l, l.contains("gate=true") && l.contains("level=4") && l.contains("IWLAN"))
        assertTrue(CallSwitchLog.callStart(false, null, CallSwitchLog.VoiceNet.UNKNOWN).render().contains("level=0"))
    }

    @Test fun `probe, switch, near, mic and privacy lines name their closed codes`() {
        assertTrue(CallSwitchLog.probeResult(ProbeState.SILENT, RouteReason.PROBE_NEEDED, 2).render().contains("SILENT"))
        val sw = CallSwitchLog.switchDone(FarChoice.SINK, 40, CallSwitchLog.ProofLabel.NOT_NEEDED, CallSwitchLog.GateLabel.PENDING).render()
        assertTrue(sw, sw.contains("SINK") && sw.contains("gap=40ms") && sw.contains("PENDING"))
        assertTrue(CallSwitchLog.nearDecision(NearBasis.INFERRED, CallSwitchLog.NearWhy.CORRELATED).render().contains("CORRELATED"))
        assertTrue(CallSwitchLog.micPath(CallSwitchLog.MicPath.REFUSED_NOT_CLEARED, null).render().contains("REFUSED_NOT_CLEARED"))
        val pr = CallSwitchLog.sinkPrivacy(SinkPrivacyGuard.CloseReason.FOREIGN_PLAYER, 600).render()
        assertTrue(pr, pr.contains("FOREIGN_PLAYER") && pr.contains("zeroed=600ms"))
    }

    private class W : RoutePorts {
        var now = 0L; val lines = ArrayList<String>(); var summary: CallSummary? = null
        override fun nowMs() = now
        override fun readInputs(state: RouteState, probe: ProbeState) = RouteOrchestratorTest.base(4_000).copy(probe = probe, nowMs = now)
        override fun probe() = ProbeState.HEARD
        override fun switchTo(far: FarChoice) = SwitchResult.OK
        override fun closeCandidate() {}
        override fun declare(decision: RouteDecision, lostMs: Long, switches: Int) {}
        override fun logStay(decision: RouteDecision) {}
        override fun logSwitched(to: FarChoice, decision: RouteDecision, used: Int) {}
        override fun logProbe(result: ProbeState, why: RouteReason?, count: Int) { lines += "probe:$result:$count" }
        override fun logSwitchDone(to: FarChoice, gapMs: Long) { lines += "switchdone:$to" }
        override fun logSummary(summary: CallSummary) { this.summary = summary }
    }

    @Test fun `one summary line per call counts the segments, swaps, probes and failures, and an unjudged verdict is UNKNOWN not OK`() {
        val w = W(); val o = RouteOrchestrator(w)
        o.tick(); o.tick()
        o.finish()
        assertEquals(listOf("probe:HEARD:1", "switchdone:SINK"), w.lines)
        val s = w.summary!!
        assertEquals(2, s.segments); assertEquals(1, s.swaps); assertEquals(1, s.probes); assertEquals(0, s.failures)
        assertEquals(CallSwitchLog.VerdictLabel.UNKNOWN, s.verdict)
        val line = CallSwitchLog.summary(s).render()
        assertTrue(line, line.contains("segments=2") && line.contains("swaps=1") && line.contains("verdict=UNKNOWN"))
    }
}
