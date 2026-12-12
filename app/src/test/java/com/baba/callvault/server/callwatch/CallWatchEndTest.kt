/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design §5.5 / §5.14 rows H2 (ENDING, new edge, two files), N-H2 (backstop, 4 h cap) on the core with a fake capture and clock. */
class CallWatchEndTest {
    private var now = 1_000L
    private val env = object : WatchEnv {
        override fun elapsed() = now
        override fun wall() = 1_700_000_000_000L + now
        override fun pkg() = PkgState.PRESENT
        override fun isStopped(): Boolean? = false
        override fun mainRunning(): Boolean? = false
    }
    private val started = mutableListOf<String>()
    private val stopped = mutableListOf<Pair<String, String>>()
    private val facts = mutableMapOf<String, MutableMap<String, String>>()
    private var n = 0
    private val capture = object : WatchCapture {
        override fun start(sessionId: String, incoming: Boolean?, flags: Set<String>) = WatchCapture.Claim.STARTED.also { started += sessionId }
        override fun stop(sessionId: String, cause: String) { stopped += sessionId to cause }
        override fun note(sessionId: String, facts: Map<String, String>) { this@CallWatchEndTest.facts.getOrPut(sessionId) { mutableMapOf() }.putAll(facts) }
        override val enabled = true
    }
    private val log = CallWatchLog({ 0L })
    private val core = CallWatch(env, { CellRead(WatchCell.RECORD, "measured") }, log, capture, { "s${n++}" }).apply {
        arm(CallWatchPolicy(true, true, true, false, false, false, "voice_call", "aac", 64_000, false), 2, true)
        setUidObserver(true)
    }

    private fun push(e: Edge) = core.onPush(CallPush("sub1", e, 1))
    private fun tickFor(ms: Long, mode: Int?, telecom: Boolean?) { val end = now + ms; while (now < end) { now += 1_000; core.tick(mode, telecom) } }

    @Test fun `IDLE puts the session in ENDING, then it stops 35 s after the carrier signals go quiet`() {
        push(Edge.PRECISE_INCOMING); push(Edge.PRECISE_IDLE)
        assertEquals(CallWatchSessions.State.ENDING, core.liveSession()?.state)
        tickFor(30_000, 0, false); assertTrue(stopped.isEmpty())
        tickFor(10_000, 0, false)
        assertEquals(listOf("s0" to "idle"), stopped)
        assertNull(core.liveSession())
        assertTrue(facts.getValue("s0").containsKey("idle_at")); assertEquals("idle", facts.getValue("s0")["end_cause"])
    }

    @Test fun `M2 - a VoIP mode after IDLE never extends the carrier file`() {
        push(Edge.PRECISE_INCOMING); push(Edge.PRECISE_IDLE)
        tickFor(40_000, 3, false)
        assertEquals("idle", stopped.single().second)
        assertTrue(log.snapshot().any { it.contains("voip_seen=1") })
    }

    @Test fun `H2 - a new start edge during ENDING stops the old session and starts a new one (two files)`() {
        push(Edge.PRECISE_INCOMING); push(Edge.PRECISE_IDLE)
        push(Edge.PRECISE_INCOMING)
        assertEquals(listOf("s0", "s1"), started)
        assertEquals("s0" to "new_edge", stopped.single())
        assertEquals(CallWatchSessions.State.RECORDING, core.liveSession()?.state)
    }

    @Test fun `a non-IDLE push of the same call during ENDING goes back to RECORDING`() {
        push(Edge.PRECISE_INCOMING); push(Edge.PRECISE_IDLE); push(Edge.PRECISE_ACTIVE)
        assertEquals(CallWatchSessions.State.RECORDING, core.liveSession()?.state)
    }

    @Test fun `N-H2 - no push for 30 min enters ENDING (backstop), all unreadable then stops at 120 s`() {
        push(Edge.PRECISE_INCOMING)
        tickFor(CarrierEndRule.BACKSTOP_MS, null, null)
        assertEquals(CallWatchSessions.State.ENDING, core.liveSession()?.state)
        tickFor(121_000, null, null)
        assertEquals("backstop_unreadable", stopped.single().second)
    }

    @Test fun `N-H2 - a readable up keeps a long call, until the 4 h cap`() {
        push(Edge.PRECISE_INCOMING)
        var t = 0L
        while (stopped.isEmpty() && t < 5L * 3600_000) { now += 60_000; t += 60_000; core.onPush(CallPush("sub1", Edge.PRECISE_ACTIVE, 1)); core.tick(2, true) }
        assertEquals("max_len", stopped.single().second)
    }

    @Test fun `disarm stops a live session by its own id`() {
        push(Edge.PRECISE_INCOMING)
        core.liveSession()?.let { core.stopOwn(it.id, "disarm_switch_off") }
        assertEquals("disarm_switch_off", stopped.single().second)
    }
}
