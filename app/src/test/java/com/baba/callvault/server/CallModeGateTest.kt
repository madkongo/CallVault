/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.CallModeGate.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #569 r4, design §1.5 and §1.6: the gate's rules W-a to W-d', the ending count, the revoke. Pure: samples in, state out. */
class CallModeGateTest {
    private val inCall = CallMode.IN_CALL
    private val inComm = CallMode.IN_COMMUNICATION
    private val normal = CallMode.NORMAL

    /** A witness all-clear for IN_COMMUNICATION after a break. */
    private fun clear(managed: Boolean? = true, foreign: Boolean? = false, player: Boolean? = false) = Witness(managed, foreign, player, "root", probed = true)
    private fun managed(m: Boolean?) = Witness(m, null, null, "root")

    private fun sample(mode: Int?, at: Long, w: Witness? = null, doneAt: Long = at) = ModeSample(mode, threw = false, witness = w, startedAtMs = at, doneAtMs = doneAt)

    private fun gate(composite: Boolean = false) = CallModeGate(hasComposite = composite)

    @Test
    fun `IN_CALL opens, and before IN_CALL a NORMAL or RINGTONE is not yet`() {
        val g = gate()
        assertEquals(Verdict.NOT_YET, g.observe(sample(CallMode.RINGTONE, 0)).verdict)
        assertEquals(Verdict.NOT_YET, g.observe(sample(normal, 1_000)).verdict)
        assertEquals(Verdict.OPEN, g.observe(sample(inCall, 2_000)).verdict)
    }

    @Test
    fun `the ending count needs four samples over three seconds that Telecom does not call managed, and then the call ended at the last IN_CALL`() {
        val g = gate()
        g.observe(sample(inCall, 0, doneAt = 5))
        assertEquals(Verdict.ENDING, g.observe(sample(normal, 1_000, managed(false))).verdict)
        assertEquals(Verdict.ENDING, g.observe(sample(normal, 2_000, managed(false))).verdict)
        assertEquals(Verdict.ENDING, g.observe(sample(normal, 3_000, managed(false))).verdict)
        val last = g.observe(sample(normal, 4_000, managed(false)))
        assertEquals(Verdict.ENDED, last.verdict)
        assertEquals("the last moment the call is known to have been up", 5L, last.callEndedAtMs)
    }

    @Test
    fun `four counted samples inside three seconds are still ending`() {
        val g = gate()
        g.observe(sample(inCall, 0))
        var state = g.observe(sample(normal, 100, managed(false)))
        for (at in listOf(200L, 300L, 400L)) state = g.observe(sample(normal, at, managed(false)))
        assertEquals(4, state.endingCount)
        assertEquals(Verdict.ENDING, state.verdict)
        assertEquals(Verdict.ENDED, g.observe(sample(normal, 3_100, managed(false))).verdict)
    }

    @Test
    fun `W-b a NORMAL while Telecom says managed never advances the count, however long it lasts`() {
        val g = gate(composite = true)
        g.observe(sample(inCall, 0))
        var state = g.observe(sample(normal, 1_000, managed(true)))
        for (i in 2..40) state = g.observe(sample(normal, i * 1_000L, managed(true)))
        assertEquals(0, state.endingCount)
        assertEquals(Verdict.ENDING, state.verdict)
        assertNull(state.callEndedAtMs)
    }

    @Test
    fun `an unreadable mode never advances the count, and is not a verdict`() {
        val g = gate()
        g.observe(sample(inCall, 0))
        g.observe(sample(normal, 1_000, managed(false)))
        g.observe(sample(null, 2_000))
        g.observe(sample(null, 3_000))
        val state = g.observe(sample(normal, 4_000, managed(false)))
        assertEquals("only the two NORMAL samples counted", 2, state.endingCount)
        assertEquals(Verdict.ENDING, state.verdict)
    }

    @Test
    fun `an unreadable mode keeps the last verdict`() {
        val g = gate()
        g.observe(sample(inCall, 0))
        assertEquals(Verdict.OPEN, g.observe(sample(null, 1_000)).verdict)
    }

    @Test
    fun `without a composite IN_COMMUNICATION is never open`() {
        val g = gate(composite = false)
        g.observe(sample(inCall, 0))
        val state = g.observe(sample(inComm, 1_000, clear()))
        assertEquals(Verdict.MODE_REFUSED, state.verdict)
        assertEquals("mode-refused(mode=3)", state.why)
    }

    @Test
    fun `with a composite IN_COMMUNICATION before IN_CALL is refused, after IN_CALL it is open while nothing broke`() {
        val g = gate(composite = true)
        assertEquals(Verdict.MODE_REFUSED, g.observe(sample(inComm, 0)).verdict)
        g.observe(sample(inCall, 1_000))
        assertEquals(Verdict.OPEN, g.observe(sample(inComm, 2_000)).verdict)
        assertEquals(Verdict.OPEN, g.observe(sample(inComm, 3_000)).verdict)
    }

    @Test
    fun `W-a a flicker whose every sample is managed keeps the continuity, so IN_COMMUNICATION after it is open without a witness`() {
        val g = gate(composite = true)
        g.observe(sample(inCall, 0))
        g.observe(sample(inComm, 1_000))
        for (i in 2..6) g.observe(sample(normal, i * 1_000L, managed(true)))
        val state = g.observe(sample(inComm, 7_000))
        assertEquals(Verdict.OPEN, state.verdict)
    }

    @Test
    fun `W-a one flicker sample that is not managed breaks the continuity, and IN_COMMUNICATION then needs W-c`() {
        for (broken in listOf(false, null)) {
            val g = gate(composite = true)
            g.observe(sample(inCall, 0))
            g.observe(sample(inComm, 1_000))
            g.observe(sample(normal, 2_000, managed(true)))
            g.observe(sample(normal, 3_000, managed(broken)))
            g.observe(sample(normal, 4_000, managed(true)))
            val state = g.observe(sample(inComm, 5_000, clear(managed = broken)))
            assertEquals("managed=$broken in the flicker, still $broken after", Verdict.MODE_REFUSED, state.verdict)
            assertEquals("mode-refused(mode=3)", state.why)
        }
    }

    @Test
    fun `W-c after a break needs managed, no foreign recorder and no foreign player, all from one sample`() {
        fun afterBreak(w: Witness?): CallModeGate.Verdict {
            val g = gate(composite = true)
            g.observe(sample(inCall, 0))
            g.observe(sample(null, 1_000))
            return g.observe(sample(inComm, 2_000, w)).verdict
        }
        assertEquals(Verdict.OPEN, afterBreak(clear()))
        assertEquals(Verdict.MODE_REFUSED, afterBreak(clear(managed = false)))
        assertEquals(Verdict.MODE_REFUSED, afterBreak(clear(managed = null)))
        assertEquals(Verdict.MODE_REFUSED, afterBreak(clear(foreign = true)))
        assertEquals(Verdict.MODE_REFUSED, afterBreak(clear(player = true)))
        assertEquals("an unreadable probe refuses", Verdict.MODE_REFUSED, afterBreak(clear(foreign = null)))
        assertEquals("an unreadable probe refuses", Verdict.MODE_REFUSED, afterBreak(clear(player = null)))
        assertEquals("no witness at all refuses", Verdict.MODE_REFUSED, afterBreak(null))
    }

    @Test
    fun `W-c names the probe that refused`() {
        val g = gate(composite = true)
        g.observe(sample(inCall, 0))
        g.observe(sample(null, 1_000))
        assertEquals("witness-refused(foreign)", g.observe(sample(inComm, 2_000, clear(foreign = true))).why)
        assertEquals("witness-refused(player)", g.observe(sample(inComm, 3_000, clear(player = true))).why)
    }

    @Test
    fun `a read gap longer than three seconds breaks the continuity, three seconds exactly does not`() {
        val exact = gate(composite = true)
        exact.observe(sample(inCall, 0))
        assertEquals(Verdict.OPEN, exact.observe(sample(inComm, 3_000)).verdict)

        val over = gate(composite = true)
        over.observe(sample(inCall, 0))
        assertEquals("no witness after a gap: refused", Verdict.MODE_REFUSED, over.observe(sample(inComm, 3_001)).verdict)

        val witnessed = gate(composite = true)
        witnessed.observe(sample(inCall, 0))
        assertEquals("with the witness all clear: open", Verdict.OPEN, witnessed.observe(sample(inComm, 3_500, clear())).verdict)
    }

    @Test
    fun `another mode breaks the continuity, resets the ending and is refused`() {
        val g = gate(composite = true)
        g.observe(sample(inCall, 0))
        g.observe(sample(normal, 1_000, managed(false)))
        val state = g.observe(sample(4, 2_000, managed(true)))
        assertEquals(Verdict.MODE_REFUSED, state.verdict)
        assertEquals(0, state.endingCount)
        assertEquals("mode-refused(mode=4)", state.why)
    }

    @Test
    fun `a revoke after the call ended clears callEndedAtMs and says the pause was not managed`() {
        val g = gate()
        g.observe(sample(inCall, 0, doneAt = 3))
        for (i in 1..4) g.observe(sample(normal, i * 1_000L, managed(null)))
        assertEquals(3L, g.state().callEndedAtMs)
        val state = g.observe(sample(inCall, 25_000))
        assertEquals(Verdict.OPEN, state.verdict)
        assertNull("a revoke clears it", state.callEndedAtMs)
        assertEquals(1, state.resumes)
        assertEquals(ManagedSpan.UNKNOWN, state.lastResume!!.managed)
        assertTrue(state.lastResume!!.wasEnded)
    }

    @Test
    fun `a pause with a managed false sample is a new call, a pause with managed true throughout is the same call`() {
        val gFalse = gate()
        gFalse.observe(sample(inCall, 0))
        gFalse.observe(sample(normal, 1_000, managed(true)))
        gFalse.observe(sample(normal, 2_000, managed(false)))
        assertEquals(ManagedSpan.FALSE, gFalse.observe(sample(inCall, 3_000)).lastResume!!.managed)

        val gTrue = gate()
        gTrue.observe(sample(inCall, 0))
        gTrue.observe(sample(normal, 1_000, managed(true)))
        gTrue.observe(sample(normal, 2_000, managed(true)))
        val state = gTrue.observe(sample(inCall, 3_000))
        assertEquals(ManagedSpan.TRUE, state.lastResume!!.managed)
        assertFalse(state.lastResume!!.wasEnded)
        assertEquals("the pause began at the first flicker sample", 1_000L, state.lastResume!!.pauseStartMs)
    }

    @Test
    fun `the witness has answered once a sample carried a managed value, and a null does not count`() {
        val g = gate()
        assertFalse(g.observe(sample(inCall, 0, managed(null))).witnessAnswered)
        assertTrue(g.observe(sample(inCall, 1_000, managed(false))).witnessAnswered)
        assertTrue("never cleared", g.observe(sample(inCall, 2_000, managed(null))).witnessAnswered)
    }

    @Test
    fun `what each sample needs read, only when a rule needs it`() {
        val g = gate(composite = true)
        assertFalse("before IN_CALL nothing is needed", g.needs(normal, 0, preopen = false, demand = true).managed)
        g.observe(sample(inCall, 0))
        assertFalse(g.needs(inCall, 1_000, preopen = false, demand = true).managed)
        assertFalse("continuous IN_COMMUNICATION needs nothing", g.needs(inComm, 1_000, preopen = false, demand = true).managed)
        assertTrue("a flicker needs managed", g.needs(normal, 1_000, preopen = false, demand = false).managed)
        assertFalse("and not the probes", g.needs(normal, 1_000, preopen = false, demand = false).foreign)
        val broken = g.needs(inComm, 4_000, preopen = false, demand = false)
        assertTrue("after a gap IN_COMMUNICATION needs managed and the probes", broken.managed && broken.foreign)
        assertTrue("every pre-open needs managed", g.needs(inCall, 1_000, preopen = true, demand = false).managed)
        assertFalse("but IN_CALL needs no probes", g.needs(inCall, 1_000, preopen = true, demand = false).foreign)
    }

    @Test
    fun `ENDED with nothing open needs no witness, with an incident open it does`() {
        val g = gate()
        g.observe(sample(inCall, 0))
        for (i in 1..4) g.observe(sample(normal, i * 1_000L, managed(false)))
        assertFalse(g.needs(normal, 10_000, preopen = false, demand = false).managed)
        assertTrue(g.needs(normal, 10_000, preopen = false, demand = true).managed)
    }

    @Test
    fun `not composite never needs the probes`() {
        val g = gate(composite = false)
        g.observe(sample(inCall, 0))
        assertFalse(g.needs(inComm, 4_000, preopen = true, demand = true).foreign)
    }
}
