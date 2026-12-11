/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #496, design E2 §1.5 with round 3 M1 (the proof is read over the connection that just authenticated, BEFORE the close),
 * the recorder checks C1/C2 and step 6, and every stop. Fakes only: no phone, no clock (a fake pause moves the fake time).
 */
class PairingHopTest {

    private class FakeClock : PairingClock {
        var last: Long? = null
        var src: ClockSource? = null
        var mk = HopMarker(HopStage.NONE, 0)
        var tried = 0L
        var ineffective = 0
        override fun lastKeyAuthWall() = last
        override fun setLastKeyAuth(wall: Long, source: ClockSource) { last = wall; src = source }
        override fun source() = src
        override fun marker() = mk
        override fun setMarker(marker: HopMarker) { mk = marker }
        override fun lastTryWall() = tried
        override fun setLastTryWall(wall: Long) { tried = wall }
        override fun ineffectiveHops() = ineffective
        override fun setIneffectiveHops(count: Int) { ineffective = count }
    }

    private class FakeSteps(val clock: FakeClock) : HopSteps {
        val calls = mutableListOf<String>()
        val said = mutableListOf<String>()
        var nowMs = 0L
        var vetoAfterCalls: String? = null // veto turns true once this call was made
        var vetoed = false
        var wdConnects = true
        var fire = FireResult.FIRED
        var listenerAfterMs = 1_000L
        var recorder = ArrayDeque(listOf(RecorderState.ALIVE, RecorderState.ALIVE, RecorderState.ALIVE))
        var recorderAtStart = RecorderState.ALIVE
        var truth = ArrayDeque<PairingRead>()
        var close = CloseResult.CLOSED
        var adbdBack = true
        var relaunch: Relaunch = Relaunch.Back(4_900)
        var markerAtFire: HopMarker? = null
        var markerAtClose: HopMarker? = null
        var gateFinishedAtRelaunch: Boolean? = null
        var gateFinished = false
        var released = 0
        var recorderCalls = 0
        var throwAt: String? = null

        private fun call(n: String) { calls += n; if (throwAt == n) error("boom") ; if (vetoAfterCalls == n) vetoed = true }
        override fun vetoed() = vetoed
        override fun elapsedMs() = nowMs
        override fun nowWall() = 1_000_000L + nowMs
        override fun bootCount() = 7
        override suspend fun pause(ms: Long) { nowMs += ms }
        override fun connectViaWirelessDebugging(): Boolean { call("wd"); return wdConnects }
        override fun fireTcpip(): FireResult { call("fire"); markerAtFire = clock.mk; return fire }
        override fun connectLoopbackOnce(): Boolean { call("connect"); return nowMs >= listenerAfterMs }
        override fun recorderState(): RecorderState { call("recorder"); recorderCalls++; return if (recorderCalls == 1 && calls.count { it == "fire" } == 0) recorderAtStart else recorder.removeFirstOrNull() ?: RecorderState.ALIVE }
        override fun readTruth(): PairingRead { call("read"); return truth.removeFirstOrNull() ?: PairingRead.Unreadable(PairingRead.Why.TIMED_OUT) }
        override fun closeUsb(): CloseResult { call("close"); markerAtClose = clock.mk; return close }
        override fun awaitAdbdBack(): Boolean { call("adbd-back"); return adbdBack }
        override fun finishGate() { call("finish-gate"); gateFinished = true }
        override fun relaunchRecorder(): Relaunch { gateFinishedAtRelaunch = gateFinished; call("relaunch"); return relaunch }
        override fun askRecovery() { call("ask-recovery") }
        override fun releaseWirelessDebugging() { call("release-wd"); released++ }
        override fun say(line: SafeLine) { said += line.render() }
    }

    private fun run(
        via: PairingHop.Via = PairingHop.Via.CALL_END,
        before: PairingRead = PairingRead.Found(100L),
        setup: FakeSteps.() -> Unit = {},
    ): Triple<PairingHop.Outcome, FakeSteps, FakeClock> {
        val clock = FakeClock()
        val steps = FakeSteps(clock).apply(setup)
        val out = runBlocking { PairingHop.run(via, before, steps, clock) }
        return Triple(out, steps, clock)
    }

    @Test
    fun theHappyHopReadsTheProofBeforeItClosesTheListener() {
        val (out, s, clock) = run { truth = ArrayDeque(listOf(PairingRead.Found(900_000_000L))) }
        assertEquals(PairingHop.Outcome.Done(moved = true), out)
        assertTrue("read before close: ${s.calls}", s.calls.indexOf("read") in 0 until s.calls.indexOf("close"))
        assertEquals("the proof is read exactly once, over the loopback connection", 1, s.calls.count { it == "read" })
        assertEquals(900_000_000L, clock.last)
        assertEquals(ClockSource.READ, clock.src)
        assertEquals(HopStage.NONE, clock.mk.stage)
    }

    @Test
    fun theMarkerIsCommittedBeforeTheFireAndClearedAfterTheClose() {
        val (_, s, clock) = run { truth = ArrayDeque(listOf(PairingRead.Found(900L))) }
        assertEquals(HopMarker(HopStage.ARM_SENT, 7), s.markerAtFire)
        assertEquals("still armed while the close runs", HopStage.ARM_SENT, s.markerAtClose!!.stage)
        assertEquals(HopMarker(HopStage.NONE, 7), clock.mk)
        assertEquals(1_000_000L, clock.tried)
    }

    @Test
    fun theAlarmTriggerConnectsViaWirelessDebuggingFirstAndReleasesItAtTheEnd() {
        val (_, s, _) = run(via = PairingHop.Via.ALARM) { truth = ArrayDeque(listOf(PairingRead.Found(900L))) }
        assertEquals("wd", s.calls.first())
        assertEquals("release-wd", s.calls.last())
    }

    @Test
    fun theCallEndTriggerNeverTouchesTheSwitchItself() {
        val (_, s, _) = run { truth = ArrayDeque(listOf(PairingRead.Found(900L))) }
        assertFalse(s.calls.contains("wd"))
        assertFalse(s.calls.contains("release-wd"))
    }

    @Test
    fun noWirelessDebuggingConnectMeansNothingIsFired() {
        val (out, s, clock) = run(via = PairingHop.Via.ALARM) { wdConnects = false }
        assertEquals(PairingHop.Outcome.Failed(PairingHop.FailCode.NO_CONNECT), out)
        assertFalse(s.calls.contains("fire"))
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertTrue("the alarm path puts the switch back", s.calls.contains("release-wd"))
    }

    @Test
    fun aCallBeforeTheFireStopsTheHopWithNothingSent() {
        val (out, s, clock) = run { vetoed = true }
        assertEquals(PairingHop.Outcome.Cancelled(PairingHop.Stage.BEFORE_FIRE), out)
        assertFalse(s.calls.contains("fire"))
        assertEquals(HopStage.NONE, clock.mk.stage)
    }

    @Test
    fun aBusyLockMeansNoRestartAndAClearMarker() {
        val (out, s, clock) = run { fire = FireResult.BUSY }
        assertEquals(PairingHop.Outcome.Failed(PairingHop.FailCode.BUSY), out)
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertFalse(s.calls.contains("close"))
    }

    @Test
    fun aFireThatWasNeverSentClearsTheMarker() {
        val (out, _, clock) = run { fire = FireResult.NOT_SENT }
        assertEquals(PairingHop.Outcome.Failed(PairingHop.FailCode.NOT_SENT), out)
        assertEquals(HopStage.NONE, clock.mk.stage)
    }

    @Test
    fun aListenerThatNeverComesStillClosesAndNeverCountsAsIneffective() {
        val (out, s, clock) = run { listenerAfterMs = Long.MAX_VALUE }
        assertEquals(PairingHop.Outcome.Failed(PairingHop.FailCode.NO_LISTENER), out)
        assertTrue(s.calls.contains("close"))
        assertFalse("nothing to read over: no connection", s.calls.contains("read"))
        assertEquals(0, clock.ineffective)
        assertTrue("the wait is bounded", s.nowMs <= PairingHop.LISTENER_WAIT_MS + PairingHop.SLICE_MS)
    }

    @Test
    fun aCallDuringTheListenerWaitGoesStraightToTheClose() {
        val (_, s, _) = run { listenerAfterMs = Long.MAX_VALUE; vetoAfterCalls = "fire" }
        assertTrue(s.calls.contains("close"))
        assertFalse("no more connect tries once a call is up", s.calls.count { it == "connect" } > 1)
    }

    @Test
    fun aMovedValueCommitsTheReadingAndAnUnmovedOneCountsIneffective() {
        val (out, _, clock) = run(before = PairingRead.Found(500L)) { truth = ArrayDeque(listOf(PairingRead.Found(500L))) }
        assertEquals(PairingHop.Outcome.Ineffective, out)
        assertEquals(1, clock.ineffective)
        // Round 2 H1: every read that is a time is the clock (the truth wins), moved or not.
        assertEquals(500L, clock.last)
        assertEquals(ClockSource.READ, clock.src)
    }

    @Test
    fun aMovedHopResetsTheIneffectiveCount() {
        val clock = FakeClock().apply { ineffective = 1 }
        val steps = FakeSteps(clock).apply { truth = ArrayDeque(listOf(PairingRead.Found(900L))) }
        runBlocking { PairingHop.run(PairingHop.Via.CALL_END, PairingRead.Found(100L), steps, clock) }
        assertEquals(0, clock.ineffective)
    }

    @Test
    fun anUnreadableProofStampsOurClockAsUnverified() {
        val (out, _, clock) = run(before = PairingRead.Unreadable(PairingRead.Why.TIMED_OUT)) { }
        assertEquals(PairingHop.Outcome.Done(moved = null), out)
        assertEquals(ClockSource.HOP_UNCONFIRMED, clock.src)
        assertEquals(0, clock.ineffective)
    }

    @Test
    fun withNoEarlierReadingAFoundValueNearNowIsMoved() {
        val (out, _, clock) = run(before = PairingRead.Unreadable(PairingRead.Why.TIMED_OUT)) { truth = ArrayDeque(listOf(PairingRead.Found(1_000_500L))) }
        assertEquals(PairingHop.Outcome.Done(moved = true), out)
        assertEquals(1_000_500L, clock.last)
    }

    @Test
    fun withNoEarlierReadingAnOldFoundValueIsIneffective() {
        val (out, _, _) = run(before = PairingRead.Unreadable(PairingRead.Why.TIMED_OUT)) { truth = ArrayDeque(listOf(PairingRead.Found(5L))) }
        assertEquals(PairingHop.Outcome.Ineffective, out)
    }

    // ---- the recorder (C1, C2, step 6) ----

    @Test
    fun aRecorderThatSurvivesBothRestartsIsNeverRelaunched() {
        val (_, s, _) = run { truth = ArrayDeque(listOf(PairingRead.Found(900L))) }
        assertFalse(s.calls.contains("relaunch"))
        assertEquals("one check at the start plus C1 and C2", 3, s.recorderCalls)
    }

    @Test
    fun aRecorderLostAfterTcpipIsRelaunchedAfterTheCloseAndAfterTheGateIsFinished() {
        val (_, s, _) = run {
            truth = ArrayDeque(listOf(PairingRead.Found(900L)))
            recorder = ArrayDeque(listOf(RecorderState.LOST, RecorderState.ALIVE))
        }
        assertTrue(s.calls.indexOf("relaunch") > s.calls.indexOf("close"))
        assertEquals("the hop's own probe gate must be finished before ensureRunning", true, s.gateFinishedAtRelaunch)
        assertTrue(s.said.any { it.contains("relaunched") })
    }

    @Test
    fun aRecorderLostAfterUsbIsRelaunchedToo() {
        val (_, s, _) = run {
            truth = ArrayDeque(listOf(PairingRead.Found(900L)))
            recorder = ArrayDeque(listOf(RecorderState.ALIVE, RecorderState.LOST))
        }
        assertTrue(s.calls.contains("relaunch"))
    }

    @Test
    fun anUnknownRecorderReadIsTreatedAsLost() {
        val (_, s, _) = run { truth = ArrayDeque(listOf(PairingRead.Found(900L))); recorder = ArrayDeque(listOf(RecorderState.UNKNOWN, RecorderState.ALIVE)) }
        assertTrue(s.calls.contains("relaunch"))
    }

    @Test
    fun aRecorderThatWasNotUpAtTheStartIsNotOursToRelaunch() {
        val (_, s, _) = run {
            truth = ArrayDeque(listOf(PairingRead.Found(900L)))
            recorderAtStart = RecorderState.LOST
            recorder = ArrayDeque(listOf(RecorderState.LOST, RecorderState.LOST))
        }
        assertFalse(s.calls.contains("relaunch"))
    }

    @Test
    fun aCallAtRepairTimeHandsTheRelaunchToTheCall() {
        val (_, s, _) = run {
            truth = ArrayDeque(listOf(PairingRead.Found(900L)))
            recorder = ArrayDeque(listOf(RecorderState.LOST, RecorderState.LOST))
            vetoAfterCalls = "close"
        }
        assertFalse(s.calls.contains("relaunch"))
        assertTrue(s.said.any { it.contains("handed to the call") })
    }

    @Test
    fun aRelaunchThatFailsAsksTheKeepAliveRecovery() {
        val (_, s, _) = run {
            truth = ArrayDeque(listOf(PairingRead.Found(900L)))
            recorder = ArrayDeque(listOf(RecorderState.LOST, RecorderState.LOST))
            relaunch = Relaunch.NotBack(RelaunchFail.TIMEOUT)
        }
        assertTrue(s.calls.contains("ask-recovery"))
    }

    @Test
    fun aVetoedCloseLeavesTheMarkerAndRepairsNowWhenNoCallIsUp() {
        val (_, s, clock) = run {
            truth = ArrayDeque(listOf(PairingRead.Found(900L)))
            close = CloseResult.BUSY
            recorder = ArrayDeque(listOf(RecorderState.LOST, RecorderState.ALIVE))
        }
        assertEquals(HopStage.ARM_SENT, clock.mk.stage)
        assertTrue("step 6': no further restart is planned, repair now", s.calls.contains("relaunch"))
        assertFalse("no second restart happened, so no wait for adbd", s.calls.contains("adbd-back"))
    }

    @Test
    fun c2IsReadOnlyAfterAdbdIsSeenBack() {
        val (_, s, _) = run { truth = ArrayDeque(listOf(PairingRead.Found(900L))) }
        val closeAt = s.calls.indexOf("close")
        val backAt = s.calls.indexOf("adbd-back")
        val c2At = s.calls.lastIndexOf("recorder")
        assertTrue("adbd back ($backAt) after close ($closeAt) and before C2 ($c2At)", closeAt < backAt && backAt < c2At)
    }

    @Test
    fun aCloseThatFindsAnotherAppsPortLeavesItAndClearsOurMarker() {
        val (_, _, clock) = run { truth = ArrayDeque(listOf(PairingRead.Found(900L))); close = CloseResult.NOT_OURS }
        assertEquals(HopStage.NONE, clock.mk.stage)
    }

    // ---- throws, budget ----

    @Test
    fun aThrowAtAnyStepStillFinishesTheGateAndNeverEscapes() {
        for (at in listOf("wd", "fire", "connect", "read", "close", "recorder", "adbd-back")) {
            val (out, s, _) = run(via = PairingHop.Via.ALARM) { throwAt = at; truth = ArrayDeque(listOf(PairingRead.Found(900L))) }
            assertTrue("throw at $at must be a Failed outcome, was $out", out is PairingHop.Outcome.Failed)
            assertTrue("gate finished after a throw at $at", s.gateFinished)
        }
    }

    @Test
    fun aThrowAfterTheFireStillTriesToCloseTheListener() {
        val (_, s, _) = run { throwAt = "read" }
        assertTrue("close attempted after a throw while the listener is open: ${s.calls}", s.calls.contains("close"))
    }

    @Test
    fun theHopStopsBeforeTheFireWhenItsBudgetIsSpent() {
        val (out, s, _) = run { nowMs = PairingHop.HOP_BUDGET_MS + 1 }
        assertEquals(PairingHop.Outcome.Cancelled(PairingHop.Stage.BUDGET), out)
        assertFalse(s.calls.contains("fire"))
    }
}
