/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingClosePass.Inputs
import com.baba.callvault.integrations.adb.PairingClosePass.Verdict
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #496, design E2 round 3 M2: the C+ close pass. Its own rules (trusted Wi-Fi for EVERY trigger, the enable gate, not-ours, Auto Blocker,
 * a call, a back-off), its connect step, the other-boot rule, and its recorder repair.
 */
class PairingClosePassTest {

    private fun armed(boot: Int = 7) = HopMarker(HopStage.ARM_SENT, boot)

    private fun inputs() = Inputs(
        modeActive = true, marker = armed(), bootCount = 7, callBusy = false, wifiConnected = true, networkTrusted = true, adbdUp = false,
        gateRefuses = false, blocked = false, wdOnNotOurs = false, lastTryWall = 0L, nowWall = 10_000_000L,
    )

    private fun v(i: Inputs) = PairingClosePass.decide(i).verdict

    @Test fun anArmedListenerOnTrustedWifiRunsAndNeedsWirelessDebugging() {
        val d = PairingClosePass.decide(inputs())
        assertEquals(Verdict.RUN, d.verdict)
        assertTrue(d.needsWirelessDebugging)
    }

    @Test fun whenAdbdIsAlreadyUpNoWirelessDebuggingWriteIsNeeded() {
        val d = PairingClosePass.decide(inputs().copy(adbdUp = true, gateRefuses = true, blocked = true, wdOnNotOurs = true))
        assertEquals("the WD rules only guard a WD write", Verdict.RUN, d.verdict)
        assertFalse(d.needsWirelessDebugging)
    }

    @Test fun nothingToCloseWithoutAMarker() = assertEquals(Verdict.NOTHING_TO_CLOSE, v(inputs().copy(marker = HopMarker(HopStage.NONE, 7))))
    @Test fun aMarkerOfAnotherBootIsClearedNotClosed() = assertEquals(Verdict.CLEAR_MARKER, v(inputs().copy(marker = armed(6))))
    @Test fun anotherModeIsNotOurs() = assertEquals(Verdict.NOT_THIS_MODE, v(inputs().copy(modeActive = false)))
    @Test fun aCallInTheWayWaits() = assertEquals(Verdict.CALL, v(inputs().copy(callBusy = true)))

    @Test
    fun trustedWifiIsRequiredForAWirelessDebuggingWriteOnly() {
        // Round 2: with adbd up the close is a loopback connect and needs no network (PairingCloseAlwaysTest); only a write is gated.
        for (adbdUp in listOf(false)) {
            assertEquals(Verdict.NETWORK, v(inputs().copy(adbdUp = adbdUp, wifiConnected = false)))
            assertEquals(Verdict.NETWORK, v(inputs().copy(adbdUp = adbdUp, networkTrusted = false)))
        }
    }

    @Test fun theEnableGateStopsAWirelessDebuggingWrite() = assertEquals(Verdict.GATE, v(inputs().copy(gateRefuses = true)))
    @Test fun autoBlockerStopsAWrite() = assertEquals(Verdict.BLOCKED, v(inputs().copy(blocked = true)))
    @Test fun aUsersOwnSwitchIsNotOurs() = assertEquals(Verdict.NOT_OUR_ON, v(inputs().copy(wdOnNotOurs = true)))
    @Test fun aFailedTryBacksOffFiveMinutes() {
        assertEquals(Verdict.BACKING_OFF, v(inputs().copy(lastTryWall = 10_000_000L - 4 * 60_000L)))
        assertEquals(Verdict.RUN, v(inputs().copy(lastTryWall = 10_000_000L - 6 * 60_000L)))
    }


    @Test fun aListenerTheUserWantsIsNeverClosedBySusAndTheMarkerIsDropped() =
        assertEquals(Verdict.OFFLINE_RECORDING, v(inputs().copy(offlineRecordingOn = true)))

    // ---- the run ----

    private class Steps(val clock: PairingClock) : HopSteps {
        val calls = mutableListOf<String>()
        val said = mutableListOf<String>()
        var nowMs = 0L
        var vetoed = false
        var wdConnects = true
        var listenerAfterMs = 500L
        var truth: PairingRead = PairingRead.Found(1_000_300L)
        var close = CloseResult.CLOSED
        var recorder = ArrayDeque(listOf(RecorderState.ALIVE, RecorderState.ALIVE))
        var relaunch: Relaunch = Relaunch.Back(1L)
        var markerAtClose: HopMarker? = null
        override fun vetoed() = vetoed
        override fun elapsedMs() = nowMs
        override fun nowWall() = 1_000_000L + nowMs
        override fun bootCount() = 7
        override suspend fun pause(ms: Long) { nowMs += ms }
        override fun connectViaWirelessDebugging(): Boolean { calls += "wd"; return wdConnects }
        override fun fireTcpip(): FireResult { calls += "FIRE"; return FireResult.FIRED }
        override fun connectLoopbackOnce(): Boolean { calls += "connect"; return nowMs >= listenerAfterMs }
        override fun recorderState(): RecorderState { calls += "recorder"; return recorder.removeFirstOrNull() ?: RecorderState.ALIVE }
        override fun readTruth(): PairingRead { calls += "read"; return truth }
        override fun closeUsb(): CloseResult { calls += "close"; markerAtClose = clock.marker(); return close }
        override fun awaitAdbdBack(): Boolean { calls += "adbd-back"; return true }
        override fun finishGate() { calls += "finish-gate" }
        override fun relaunchRecorder(): Relaunch { calls += "relaunch"; return relaunch }
        override fun askRecovery() { calls += "ask-recovery" }
        override fun releaseWirelessDebugging() { calls += "release-wd" }
        override fun say(line: com.baba.callvault.utils.safelog.SafeLine) { said += line.render() }
    }

    private class Clock : PairingClock {
        var last: Long? = null
        var src: ClockSource? = null
        var mk = HopMarker(HopStage.ARM_SENT, 7)
        var tried = 0L
        override fun lastKeyAuthWall() = last
        override fun setLastKeyAuth(wall: Long, source: ClockSource) { last = wall; src = source }
        override fun source() = src
        override fun marker() = mk
        override fun setMarker(marker: HopMarker) { mk = marker }
        override fun lastTryWall() = tried
        override fun setLastTryWall(wall: Long) { tried = wall }
        override fun ineffectiveHops() = 0
        override fun setIneffectiveHops(count: Int) {}
    }

    private fun run(needsWd: Boolean = true, setup: Steps.() -> Unit = {}): Triple<PairingHop.Outcome, Steps, Clock> {
        val clock = Clock()
        val steps = Steps(clock).apply(setup)
        return Triple(runBlocking { PairingClosePass.run(needsWd, steps, clock) }, steps, clock)
    }

    @Test
    fun theCloseConnectsOverLoopbackReadsTheClockClosesAndPutsTheSwitchBack() {
        val (out, s, clock) = run()
        assertEquals(PairingHop.Outcome.Done(moved = true), out)
        val order = s.calls.fold(mutableListOf<String>()) { a, c -> if (c != "connect" || a.lastOrNull() != "connect") a += c; a }
        assertEquals(listOf("wd", "recorder", "connect", "read", "close", "adbd-back", "recorder", "finish-gate", "release-wd"), order)
        assertFalse("the close pass never fires tcpip", s.calls.contains("FIRE"))
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertEquals("the loopback connect is a classic key auth: the clock moved", 1_000_300L, clock.last)
        assertEquals(ClockSource.READ, clock.src)
        assertEquals(HopStage.ARM_SENT, s.markerAtClose!!.stage)
        assertEquals(1_000_000L, clock.tried)
    }

    @Test
    fun withAdbdAlreadyUpNothingIsEnabledAndNothingIsReleased() {
        val (_, s, _) = run(needsWd = false)
        assertFalse(s.calls.contains("wd"))
        assertFalse(s.calls.contains("release-wd"))
    }

    @Test
    fun aWirelessDebuggingThatWillNotConnectEndsWithTheMarkerKeptAndTheSwitchReleased() {
        val (out, s, clock) = run { wdConnects = false }
        assertEquals(PairingHop.Outcome.Failed(PairingHop.FailCode.NO_CONNECT), out)
        assertEquals(HopStage.ARM_SENT, clock.mk.stage)
        assertTrue(s.calls.contains("release-wd"))
        assertFalse(s.calls.contains("close"))
    }

    @Test
    fun aListenerThatIsNotThereAnymoreStillAsksTheCloseWhichClearsTheMarkerWhenNothingListens() {
        val (_, s, clock) = run { listenerAfterMs = Long.MAX_VALUE; close = CloseResult.NO_LISTENER }
        assertTrue(s.calls.contains("close"))
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertTrue("bounded", s.nowMs <= PairingHop.LISTENER_WAIT_MS + PairingHop.SLICE_MS)
    }

    @Test
    fun aVetoedOrFailedCloseKeepsTheMarker() {
        for (r in listOf(CloseResult.BUSY, CloseResult.FAILED)) {
            val (_, _, clock) = run { close = r }
            assertEquals("marker kept after $r", HopStage.ARM_SENT, clock.mk.stage)
        }
    }

    @Test
    fun aRecorderLostByTheCloseIsRelaunched() {
        val (_, s, _) = run { recorder = ArrayDeque(listOf(RecorderState.ALIVE, RecorderState.LOST)) }
        assertTrue(s.calls.contains("relaunch"))
        assertTrue("relaunch comes before the switch is released", s.calls.indexOf("relaunch") < s.calls.indexOf("release-wd"))
    }

    @Test
    fun aCallArrivingBeforeTheCloseLeavesTheListenerForTheCallAndSaysSo() {
        val (out, s, clock) = run { vetoed = true }
        assertEquals(PairingHop.Outcome.Cancelled(PairingHop.Stage.BEFORE_FIRE), out)
        assertFalse(s.calls.contains("close"))
        assertEquals(HopStage.ARM_SENT, clock.mk.stage)
        assertFalse("nothing was switched on, so nothing is released", s.calls.contains("wd") || s.calls.contains("release-wd"))
    }
}
