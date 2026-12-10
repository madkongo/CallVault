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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design §5.5 (r2 H1) scoped stops, §5.4 discard / WATCH_HAS_IT race, and the sessions wire, on the pure core. */
class CallWatchHostStopTest {
    private val env = object : WatchEnv {
        override fun elapsed() = 5_000L
        override fun wall() = 1_700_000_000_000L
        override fun pkg() = PkgState.PRESENT
        override fun isStopped(): Boolean? = false
        override fun mainRunning(): Boolean? = false
    }
    private val stops = mutableListOf<String>()
    private val capture = object : WatchCapture {
        override fun start(sessionId: String, incoming: Boolean?, flags: Set<String>) = WatchCapture.Claim.STARTED
        override fun stop(sessionId: String, cause: String) { stops += cause }
        override val enabled = true
    }
    private val policy = CallWatchPolicy(true, true, true, false, false, false, "voice_call", "aac", 64_000, false)
    private val core = CallWatch(env, { CellRead(WatchCell.RECORD, "measured") }, CallWatchLog({ 0L }), capture, { "a1" }).apply {
        arm(policy, 2, true); setUidObserver(true)
        onPush(CallPush("sub1", Edge.PRECISE_INCOMING, 1))
    }

    @Test fun `only the live session's own id stops it`() {
        assertEquals("a1", core.liveSession()?.id)
        assertFalse(core.stopOwn("bb", "app_stop"))
        assertTrue(stops.isEmpty())
        assertTrue(core.stopOwn("a1", "app_stop"))
        assertNull(core.liveSession())
        assertEquals(CallWatchSessions.State.ENDED, core.sessions().single().state)
    }

    @Test fun `an app SKIP discards the live session and marks it`() {
        assertTrue(core.discard("a1"))
        assertTrue(core.isDiscarded("a1"))
        assertEquals(listOf("app_skip"), stops)
    }

    @Test fun `IDLE puts the session in ENDING, and a stop by its own id then leaves it ENDED`() {
        core.onPush(CallPush("sub1", Edge.PRECISE_IDLE, 1))
        assertTrue(stops.isEmpty())
        assertEquals(listOf(CallWatchSessions.Session("a1", CallWatchSessions.State.ENDING)), core.sessions())
        assertTrue(core.stopOwn("a1", "new_edge"))
        assertEquals(listOf(CallWatchSessions.Session("a1", CallWatchSessions.State.ENDED)), core.sessions())
    }

    @Test fun `the sessions wire round-trips and rejects anything else`() {
        val list = listOf(CallWatchSessions.Session("a1", CallWatchSessions.State.RECORDING), CallWatchSessions.Session("b2", CallWatchSessions.State.ENDED))
        assertEquals(list, CallWatchSessions.parse(CallWatchSessions.encode(list)))
        assertEquals(emptyList<CallWatchSessions.Session>(), CallWatchSessions.parse("v1;sessions="))
        assertNull(CallWatchSessions.parse("v2;sessions="))
        assertNull(CallWatchSessions.parse("v1;sessions=zz:RECORDING"))
        assertEquals("a1", CallWatchSessions.live(CallWatchSessions.encode(list))?.id)
    }
}
