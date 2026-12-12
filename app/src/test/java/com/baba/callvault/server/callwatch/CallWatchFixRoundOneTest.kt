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

/** Fix round 1 of the call-watch build review (rv-callwatch-build-gp H1, H4, H5, H6 LOW) on the pure core. */
class CallWatchFixRoundOneTest {
    private class Env : WatchEnv {
        var now = 1_000L
        var running: Boolean? = false
        var busy = false
        override fun elapsed() = now
        override fun wall() = 1_700_000_000_000L + now
        override fun pkg() = PkgState.PRESENT
        override fun isStopped(): Boolean? = false
        override fun mainRunning() = running
        override fun recorderBusy() = busy
    }

    private class Capture : WatchCapture {
        var starts = 0
        val stops = mutableListOf<String>()
        override fun start(sessionId: String, incoming: Boolean?, flags: Set<String>): WatchCapture.Claim { starts++; return WatchCapture.Claim.STARTED }
        override fun stop(sessionId: String, cause: String) { stops += cause }
        override val enabled = true
    }

    private val env = Env()
    private val log = CallWatchLog({ 0L })
    private val cap = Capture()
    private val base = CallWatchPolicy(true, true, true, false, false, false, "voice_call", "aac", 64_000, false)

    private fun core(policy: CallWatchPolicy = base) = CallWatch(env, { CellRead(WatchCell.RECORD, "measured") }, log, cap, { "s1" }).apply {
        arm(policy, 2, procVisibleNow = true)
        setUidObserver(true)
    }

    private fun CallWatch.ring() = onPush(CallPush("sub1", Edge.PRECISE_INCOMING, subId = 1, hasNumber = true))
    private fun CallWatch.answer() = onPush(CallPush("sub1", Edge.PRECISE_ACTIVE, subId = 1))
    private fun CallWatch.idle() = onPush(CallPush("sub1", Edge.PRECISE_IDLE, subId = 1))
    private fun CallWatch.last() = snapshot().records.last()

    @Test fun `H1 - an app that came back while the call rang owns the answer, so the watch starts no capture`() {
        val w = core(base.copy(fromAnswer = true))
        w.ring()
        assertTrue(log.snapshot().any { it.contains("CW_DECIDE WAIT_ANSWER") })
        assertEquals(0, cap.starts)
        env.running = true // the PHONE_STATE broadcast cold-started the app while it rang
        w.answer()
        assertEquals(0, cap.starts)
        assertNull(w.liveSession())
    }

    @Test fun `H1 - a capture the app opened before the answer is the app's, never a second one`() {
        val w = core(base.copy(fromAnswer = true))
        w.ring()
        env.busy = true // the app's own start (daemon or handoff) holds the recorder
        w.answer()
        assertEquals(0, cap.starts)
        assertEquals(CallWatch.Outcome.APP, w.last().outcome)
    }

    @Test fun `H4 - a capture that fails on the worker is missed, never recorded, and leaves no session to adopt`() {
        val w = core()
        w.ring()
        assertEquals("RECORD", w.last().verdict)
        w.onCaptureFailed("s1", "all_paths")
        assertNull(w.liveSession())
        assertTrue(w.sessions().isEmpty())
        assertEquals(CallWatch.Outcome.MISSED, w.last().outcome)
        assertEquals("CAPTURE_FAILED", w.last().verdict)
        assertTrue(log.snapshot().any { it.contains("CW_START result=failed") })
    }

    @Test fun `H4 - a failure report for another id changes nothing`() {
        val w = core()
        w.ring()
        w.onCaptureFailed("zz", "all_paths")
        assertEquals("s1", w.liveSession()?.id)
        assertEquals(CallWatch.Outcome.RECORDED, w.last().outcome)
    }

    @Test fun `H5 - a VoIP call seen during ENDING is logged as voip_seen and never keeps the session`() {
        val w = core()
        w.ring(); w.idle()
        repeat(40) { env.now += 1_000; w.tick(audioMode = 0, telecomUp = false, voipCall = true) }
        assertNull(w.liveSession())
        assertTrue(log.snapshot().any { it.contains("CW_END cause=idle") && it.contains("voip_seen=1") })
    }

    @Test fun `H6 - a session the app confirmed it adopted is forgotten by the core`() {
        val w = core()
        w.ring()
        w.stopOwn("s1", "app_stop")
        assertEquals(1, w.sessions().size)
        w.forgetEnded("s1")
        assertTrue(w.sessions().isEmpty())
    }
}
