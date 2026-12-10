/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import com.baba.callvault.server.StoppedReturnPolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design 2026-12-10 §5.14 JVM rows for the pure core: §5.3 episodes, §5.4 decide steps 1–7 with M1/M4/r2 M1, §5.8 records. */
class CallWatchTest {
    private class FakeEnv : WatchEnv {
        var now = 1_000L
        var pkg = PkgState.PRESENT
        var stopped: Boolean? = false
        var running: Boolean? = false
        var busy = false
        override fun recorderBusy() = busy
        override fun elapsed() = now
        override fun wall() = 1_700_000_000_000L + now
        override fun pkg() = pkg
        override fun isStopped() = stopped
        override fun mainRunning() = running
    }

    private class FakeCapture(var claim: WatchCapture.Claim = WatchCapture.Claim.STARTED) : WatchCapture {
        val started = mutableListOf<Set<String>>()
        val stopped = mutableListOf<String>()
        override fun start(sessionId: String, incoming: Boolean?, flags: Set<String>) = claim.also { if (it == WatchCapture.Claim.STARTED) started += flags }
        override fun stop(sessionId: String, cause: String) { stopped += cause }
        override val enabled = true
    }

    private val policy = CallWatchPolicy(true, true, true, false, false, false, "voice_call", "aac", 64_000, false)
    private val env = FakeEnv()
    private val log = CallWatchLog({ 0L })
    private var cell = CellRead(WatchCell.RECORD, "measured")

    private fun core(capture: WatchCapture = FakeCapture()) = CallWatch(env, { cell }, log, capture, { "s1" }).apply {
        arm(policy, 2, procVisibleNow = true)
        setUidObserver(true)
    }

    private fun CallWatch.ring() = onPush(CallPush("sub1", Edge.PRECISE_INCOMING, subId = 1, hasNumber = true))
    private fun CallWatch.idle() = onPush(CallPush("sub1", Edge.PRECISE_IDLE, subId = 1))
    private fun CallWatch.last() = snapshot().records.last()

    @Test fun `a dead app's call starts a capture`() {
        val cap = FakeCapture(); val w = core(cap)
        w.ring()
        assertEquals("RECORD", w.last().verdict)
        assertEquals(1, cap.started.size)
    }

    @Test fun `NOT_COVERED cell does nothing, COUNT_ONLY cell counts`() {
        cell = CellRead(WatchCell.NOT_COVERED, "api_below_30"); val w = core(); w.ring()
        assertEquals(CallWatch.Outcome.NOT_COVERED, w.last().outcome)
        cell = CellRead(WatchCell.COUNT_ONLY, "gate_shizuku"); w.idle(); w.ring()
        assertEquals("SKIP_CELL(gate_shizuku)", w.last().verdict)
    }

    @Test fun `slice 1 - no capture port forces every would-be capture to COUNT_ONLY`() {
        val w = CallWatch(env, { cell }, log).apply { arm(policy, 2, true); setUidObserver(true) }
        w.ring()
        assertEquals(WatchCell.COUNT_ONLY, w.snapshot().cell.cell)
        assertEquals("SKIP_CELL(slice1)", w.last().verdict)
    }

    @Test fun `disarmed and no spare are counted as missed`() {
        val w = CallWatch(env, { cell }, log, FakeCapture()); w.setUidObserver(true); w.ring()
        assertEquals("SKIP_DISARMED", w.last().verdict); assertEquals(CallWatch.Outcome.MISSED, w.last().outcome)
        w.idle(); w.arm(policy, 0, true); w.ring()
        assertEquals("NO_SPARE", w.last().verdict)
    }

    @Test fun `H5 - uninstalled exits, APK moved keeps watching, needs-scrcpy cell with APK moved only counts, unreadable counts`() {
        env.pkg = PkgState.UNINSTALLED; var w = core(); w.ring()
        assertEquals("SKIP_UNINSTALLED", w.last().verdict); assertTrue(w.exitRequested)
        env.pkg = PkgState.APK_MOVED; w = core(); w.ring()
        assertEquals("RECORD", w.last().verdict)
        cell = CellRead(WatchCell.RECORD, "scrcpy_only", needsScrcpy = true); w = core(); w.ring()
        assertEquals("APK_MOVED", w.last().verdict); assertEquals(CallWatch.Outcome.COUNT_CALL, w.last().outcome)
        env.pkg = PkgState.UNREADABLE; w = core(); w.ring()
        assertEquals("PKG_UNREADABLE", w.last().verdict)
    }

    /** NOT_STOPPED at the death but stopped now = someone stopped the dead app (row 6), so it reads as STOPPED_AFTER_KILL. */
    @Test fun `M2 table - every stopped verdict cached at the death maps as designed`() {
        val expected = mapOf(
            Verdict.NOT_STOPPED to "SKIP_STOPPED_AFTER_KILL", Verdict.RETURN_AFTER_OEM to "RECORD", Verdict.CAP_DAY to "RECORD",
            Verdict.STOPPED_BY_USER to "SKIP_USER_STOPPED", Verdict.STOPPED_AFTER_KILL to "SKIP_STOPPED_AFTER_KILL",
            Verdict.STOPPED_CAUSE_UNKNOWN to "SKIP_STOPPED_UNKNOWN", Verdict.STOPPED_UNKNOWN to "SKIP_STOPPED_UNKNOWN",
        )
        assertEquals(Verdict.entries.toSet(), expected.keys)
        expected.forEach { (v, word) ->
            env.stopped = true; env.running = false
            val w = core(); w.onAppDied(v); env.now += 10; w.ring()
            assertEquals("$v", word, w.last().verdict)
        }
    }

    @Test fun `stopped now with no death seen, or the flag unreadable, is SKIP_STOPPED_UNKNOWN`() {
        env.stopped = true; var w = core(); w.ring(); assertEquals("SKIP_STOPPED_UNKNOWN", w.last().verdict)
        env.stopped = null; w = core(); w.ring(); assertEquals("SKIP_STOPPED_UNKNOWN", w.last().verdict)
    }

    @Test fun `H3 - a running app is never pre-empted, however late it is`() {
        env.running = true; val cap = FakeCapture(); val w = core(cap)
        w.ring(); env.now += 60_000; w.onPush(CallPush("sub1", Edge.PRECISE_ACTIVE, 1))
        assertTrue(cap.started.isEmpty())
    }

    @Test fun `M1 - null without a seen death is PROC_UNREADABLE and never captures`() {
        env.running = null; val cap = FakeCapture(); val w = core(cap); w.ring()
        assertTrue(cap.started.isEmpty()); assertTrue(log.snapshot().any { it.contains("PROC_UNREADABLE") })
    }

    @Test fun `M1 - null after a seen death with no sign since is dead`() {
        env.running = null; val cap = FakeCapture(); val w = core(cap)
        env.now += 100; w.onAppDied(Verdict.NOT_STOPPED); env.now += 100; w.ring()
        assertEquals(1, cap.started.size)
    }

    @Test fun `M1 - a sign of the app after the death keeps it alive`() {
        env.running = null; val cap = FakeCapture(); val w = core(cap)
        env.now += 100; w.onAppDied(); env.now += 100; w.onAppSign(); w.ring()
        assertTrue(cap.started.isEmpty())
    }

    @Test fun `M1 - with no uid observer the null branch never proves dead`() {
        env.running = null; val cap = FakeCapture(); val w = core(cap); w.setUidObserver(false)
        env.now += 100; w.onAppDied(); env.now += 100; w.ring()
        assertTrue(cap.started.isEmpty())
    }

    @Test fun `M1 - false with a failed visibility self-test is treated as null`() {
        env.running = false; val cap = FakeCapture()
        val w = CallWatch(env, { cell }, log, cap, { "s1" }).apply { arm(policy, 2, procVisibleNow = false); setUidObserver(true) }
        w.ring()
        assertTrue(cap.started.isEmpty()); assertTrue(log.snapshot().any { it.contains("PROC_HIDDEN") })
    }

    @Test fun `M4 - APP_ALIVE with no app session by IDLE is missed, with an app SKIP it is not`() {
        env.running = true; var w = core(); w.ring(); w.idle()
        assertEquals("APP_ALIVE_UNRECORDED", w.last().verdict); assertEquals(CallWatch.Outcome.MISSED, w.last().outcome)
        w = core(); w.ring(); w.noteDecision(AppDecision.SKIP); w.idle()
        assertEquals(CallWatch.Outcome.APP, w.last().outcome)
        w = core(); w.ring(); w.onAppSession(); w.idle()
        assertEquals(CallWatch.Outcome.APP, w.last().outcome)
    }

    @Test fun `M4 - a capture the watch did not start (any app start path) makes the call the app's`() {
        env.running = true; val w = core(); w.ring(); env.busy = true; w.idle()
        assertEquals(CallWatch.Outcome.APP, w.last().outcome)
    }

    @Test fun `M4 - APP_ALIVE then a trusted false at OFFHOOK starts at proc_gone`() {
        env.running = true; val cap = FakeCapture(); val w = core(cap); w.ring()
        env.running = false; w.onPush(CallPush("sub1", Edge.PLAIN_OFFHOOK, 1))
        assertEquals(1, cap.started.size); assertTrue(log.snapshot().any { it.contains("CW_START at=proc_gone") })
    }

    @Test fun `r2 M1 - the app dies mid-episode - SKIP stays skipped, none starts with decision=none, DEFER_ANSWER waits for ACTIVE`() {
        env.running = true
        var cap = FakeCapture(); var w = core(cap); w.ring(); w.noteDecision(AppDecision.SKIP); env.running = false; w.onAppDied()
        assertEquals("SKIP_APP_DECIDED", w.last().verdict); assertTrue(cap.started.isEmpty())
        env.running = true; cap = FakeCapture(); w = core(cap); w.ring(); env.running = false; w.onAppDied()
        assertEquals(1, cap.started.size); assertTrue(log.snapshot().any { it.contains("at=app_death decision=none") })
        env.running = true; cap = FakeCapture(); w = core(cap); w.ring(); w.noteDecision(AppDecision.DEFER_ANSWER); env.running = false; w.onAppDied()
        assertTrue(cap.started.isEmpty()); w.onPush(CallPush("sub1", Edge.PRECISE_ACTIVE, 1)); assertEquals(1, cap.started.size)
    }

    @Test fun `OFFER from the app flags the capture ask`() {
        env.running = true; val cap = FakeCapture(); val w = core(cap); w.ring(); w.noteDecision(AppDecision.OFFER); w.idle()
        assertEquals(CallWatch.Outcome.APP, w.last().outcome)
    }

    @Test fun `step 5 - auto off is ask, a number rule is rules_pending, recording off is a skip`() {
        val cap = FakeCapture()
        val w = CallWatch(env, { cell }, log, cap, { "s1" }).apply {
            arm(policy.copy(autoIncoming = false, numberRuleIncoming = true), 2, true); setUidObserver(true)
        }
        w.ring(); assertEquals(setOf("ask", "rules_pending"), cap.started.single())
        w.idle(); w.arm(policy.copy(recordingOn = false), 2, true); w.ring()
        assertEquals("SKIP_RULE(off)", w.last().verdict)
    }

    @Test fun `record from answer waits for precise ACTIVE, or plain OFFHOOK on a plain-only registration`() {
        val cap = FakeCapture()
        val w = CallWatch(env, { cell }, log, cap, { "s1" }).apply { arm(policy.copy(fromAnswer = true), 2, true); setUidObserver(true) }
        w.ring(); assertTrue(cap.started.isEmpty())
        w.onPush(CallPush("sub1", Edge.PRECISE_ACTIVE, 1)); assertEquals(1, cap.started.size)
        w.idle()
        w.onPush(CallPush("default", Edge.PLAIN_RINGING)); assertEquals(1, cap.started.size)
        w.onPush(CallPush("default", Edge.PLAIN_OFFHOOK)); assertEquals(2, cap.started.size)
        assertTrue(log.snapshot().any { it.contains("answer_signal=none") })
    }

    @Test fun `unanswered with record-from-answer is skipped, not missed`() {
        val w = CallWatch(env, { cell }, log, FakeCapture(), { "s1" }).apply { arm(policy.copy(fromAnswer = true), 2, true); setUidObserver(true) }
        w.ring(); w.idle()
        assertEquals("NOT_ANSWERED", w.last().verdict); assertEquals(CallWatch.Outcome.SKIPPED, w.last().outcome)
    }

    @Test fun `M4 r2 - DEFAULT and per-sub pushes of one call are one episode, sub from the per-sub record`() {
        val cap = FakeCapture(); val w = core(cap)
        w.onPush(CallPush("default", Edge.PLAIN_RINGING, subId = null))
        w.onPush(CallPush("sub2", Edge.PRECISE_INCOMING, subId = 2))
        assertEquals(1, cap.started.size)
        w.onPush(CallPush("sub2", Edge.PRECISE_IDLE, 2))
        assertEquals(1, w.snapshot().records.size)
    }

    @Test fun `precise IDLE on one registration does not end an episode another registration still reports`() {
        val cap = FakeCapture(); val w = core(cap)
        w.onPush(CallPush("sub1", Edge.PRECISE_INCOMING, 1)); w.onPush(CallPush("sub2", Edge.PRECISE_INCOMING, 2))
        w.onPush(CallPush("sub1", Edge.PRECISE_IDLE, 1)); assertTrue(w.snapshot().open); assertFalse(w.ending())
        // Both IDLE: the recording session moves to ENDING (§5.5); it stops on the carrier quiet rule (CallWatchEndTest).
        w.onPush(CallPush("sub2", Edge.PRECISE_IDLE, 2)); assertTrue(w.ending())
    }

    @Test fun `the initial callback never starts an episode`() {
        val cap = FakeCapture(); val w = core(cap)
        w.onPush(CallPush("sub1", Edge.PLAIN_OFFHOOK, 1, hasNumber = true), initial = true)
        assertTrue(cap.started.isEmpty()); assertFalse(w.snapshot().open)
    }

    @Test fun `step 7 - latch held by the app is APP_OWNS (not missed), anything else busy is missed`() {
        var w = core(FakeCapture(WatchCapture.Claim.APP_OWNS)); w.ring(); assertEquals(CallWatch.Outcome.APP, w.last().outcome)
        w = core(FakeCapture(WatchCapture.Claim.LATCH_BUSY)); w.ring(); assertEquals(CallWatch.Outcome.MISSED, w.last().outcome)
    }

    @Test fun `no log line carries a number`() {
        val w = core(); w.ring(); w.idle()
        log.snapshot().forEach { assertFalse(it, Regex("\\+?\\d{7,}").containsMatchIn(it.substringAfter(' '))) }
    }
}
