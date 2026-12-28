/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server


import org.junit.Assert.assertEquals
import org.junit.Test

class GateFactsTest {
    private fun sample(at: Long, mode: Int?, managed: Boolean?) =
        ModeSample(mode, false, Witness(managed, null, null, "shell"), at, at)

    @Test fun ringingCannotProveContinuity() {
        for (managed in listOf(true, false, null)) {
            val gate = CallModeGate(true)
            gate.observe(sample(0, CallMode.IN_CALL, true))
            val down = gate.observe(sample(1000, CallMode.RINGTONE, managed))
            val evidence = if (managed == false) ManagedSpan.FALSE else ManagedSpan.UNKNOWN
            assertEquals(evidence, down.pauseManaged)
            assertEquals(0L, down.up.lastUpMs)
            val ledger = HeldBackLedger()
            ledger.hold(MissingSpan.mark(0, 1000, down.up), down.up)
            val resumed = gate.observe(sample(2000, CallMode.IN_CALL, true))
            assertEquals(evidence, resumed.lastResume!!.evidence)
            assertEquals(if (managed == false) 0L else 1000L, ledger.settle(resumed.up))
            assertEquals(0L, ledger.settle(resumed.up))
        }
    }

    @Test fun blindAfterMaybeButNeverAfterDown() {
        var now = 0L
        var mode: Int? = CallMode.IN_CALL
        val watch = DirectModeWatch(
            readMode = { ModeReadResult(mode, null) }, readWitness = { Witness(null, null, null, "shell") },
            clock = { now }, hasComposite = true, log = CaptureRecoveryLog { "test" }, manual = true,
        )
        watch.demand(true)
        watch.step(now)
        mode = null
        now = 1000L
        watch.step(now)
        assertEquals(1000L, watch.upFacts(4000).lastUpMs)
        assertEquals(4001L, watch.upFacts(4001).lastUpMs)
        mode = CallMode.NORMAL
        repeat(4) { now += 1000; watch.step(now) }
        mode = CallMode.IN_COMMUNICATION
        now += 1000
        watch.step(now)
        assertEquals(SampleClass.DOWN, watch.snapshotForTest().state.lastClass)
        assertEquals(1000L, watch.upFacts(20000).lastUpMs)
        watch.finish()
    }

    @Test fun beforeFirstCallOnlySurvivesWhenModeNeverConnects() {
        val gate = CallModeGate(false)
        val ledger = HeldBackLedger()
        ledger.hold(MissingSpan.mark(0, 500, gate.state().up), gate.state().up)
        assertEquals(500L, ledger.end(gate.state().up))
        ledger.hold(MissingSpan.mark(0, 500, gate.state().up), gate.state().up)
        val up = gate.observe(sample(600, CallMode.IN_CALL, true)).up
        assertEquals(0L, ledger.settle(up))
        assertEquals("held-back marked=500 dropped=500", ledger.line())
    }
}
