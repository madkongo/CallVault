/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** rv-callwatch-fix1: M2, M3, the §7(a) tail fact and the §7(b) voip_seen line, on the pure core. */
class CallWatchFixRoundTwoTest {
    private var now = 1_000L
    private var running: Boolean? = false
    private val env = object : WatchEnv {
        override fun elapsed() = now
        override fun wall() = 1_700_000_000_000L + now
        override fun pkg() = PkgState.PRESENT
        override fun isStopped(): Boolean? = false
        override fun mainRunning() = running
    }
    private val started = mutableListOf<String>()
    private val stopped = mutableListOf<Pair<String, String>>()
    private val facts = mutableMapOf<String, MutableMap<String, String>>()
    private val capture = object : WatchCapture {
        override fun start(sessionId: String, incoming: Boolean?, flags: Set<String>) = WatchCapture.Claim.STARTED.also { started += sessionId }
        override fun stop(sessionId: String, cause: String) { stopped += sessionId to cause }
        override fun note(sessionId: String, facts: Map<String, String>) { this@CallWatchFixRoundTwoTest.facts.getOrPut(sessionId) { mutableMapOf() }.putAll(facts) }
        override val enabled = true
    }
    private val log = CallWatchLog({ 0L })
    private val policy = CallWatchPolicy(true, true, true, false, false, false, "voice_call", "aac", 64_000, false)
    private var n = 0
    private val core = CallWatch(env, { CellRead(WatchCell.RECORD, "measured") }, log, capture, { "s${n++}" }).apply {
        arm(policy, 2, true); setUidObserver(true)
    }

    private fun push(e: Edge) = core.onPush(CallPush("sub1", e, 1))
    private fun ticks(ms: Long, mode: Int?, telecom: Boolean?, voip: Boolean = false) {
        val end = now + ms
        while (now < end) { now += 1_000; core.tick(mode, telecom, voip) }
    }

    @Test fun `M3 - a disarm closes the open episode, so after a re-arm the next call is decided`() {
        running = true // the app is alive at the first call: the episode waits for it, no session
        push(Edge.PRECISE_INCOMING)
        assertTrue(started.isEmpty())
        core.disarm("recording_off") // registrations go: this call's IDLE never arrives
        core.arm(policy, 2, true)
        running = false
        push(Edge.PRECISE_INCOMING) // the next call, the app dead now
        assertEquals(listOf("s0"), started)
    }

    @Test fun `M2 - switch off leaves a live session to end on its own rule, with its IDLE`() {
        push(Edge.PRECISE_INCOMING)
        assertTrue(core.disarm("switch_off", keepLive = true))
        assertTrue(stopped.isEmpty())
        assertNotNull(core.liveSession())
        push(Edge.PRECISE_IDLE)
        ticks(40_000, 0, false)
        assertEquals(listOf("s0" to "idle"), stopped)
        assertNull(core.liveSession())
    }

    @Test fun `M2 - any other disarm stops the live session by its own id and closes the episode`() {
        push(Edge.PRECISE_INCOMING)
        assertFalse(core.disarm("recording_off"))
        assertEquals(listOf("s0" to "disarm_recording_off"), stopped)
        assertNull(core.liveSession())
        assertFalse(core.snapshot().open)
    }

    @Test fun `7a - a quiet-rule end after IDLE notes the tail since the hang-up for the trim`() {
        push(Edge.PRECISE_INCOMING)
        now += 60_000
        push(Edge.PRECISE_IDLE)
        ticks(40_000, 0, false)
        val tail = facts.getValue("s0")["tail_ms"]?.toLong()
        assertNotNull(tail)
        assertTrue("tail $tail", tail!! in 35_000..37_000)
    }

    @Test fun `7a - a backstop end notes no tail (never trimmed)`() {
        push(Edge.PRECISE_INCOMING)
        ticks(CarrierEndRule.BACKSTOP_MS + 40_000, 0, false)
        assertEquals("backstop", stopped.single().second)
        assertNull(facts.getValue("s0")["tail_ms"])
    }

    @Test fun `7b - voip_seen belongs to one session, never to a later one`() {
        push(Edge.PRECISE_INCOMING); push(Edge.PRECISE_IDLE)
        ticks(40_000, 0, false, voip = true)
        push(Edge.PRECISE_INCOMING); push(Edge.PRECISE_IDLE)
        ticks(40_000, 0, false)
        val ends = log.snapshot().filter { it.contains("CW_END cause=idle quiet_s") }
        assertEquals(2, ends.size)
        assertTrue(ends[0], ends[0].contains("voip_seen=1"))
        assertTrue(ends[1], ends[1].contains("voip_seen=0"))
    }

    @Test fun `7b - isInCall is read only after the managed read said no managed call`() {
        var reads = 0
        assertFalse(CarrierSignals.voipOf(true) { reads++; true })
        assertFalse(CarrierSignals.voipOf(null) { reads++; true })
        assertEquals(0, reads)
        assertTrue(CarrierSignals.voipOf(false) { reads++; true })
        assertFalse(CarrierSignals.voipOf(false) { false })
    }
}
