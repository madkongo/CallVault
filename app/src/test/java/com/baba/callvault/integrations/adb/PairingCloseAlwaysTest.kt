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
 * rf/g04-e2 round 2, security HIGH + general M3 + M4 (coordinator decision): the 0.0.0.0 listener a hop leaves behind ALWAYS closes quickly.
 * Closing needs no trusted Wi-Fi when adbd is already up (loopback works on any network); the pass is bounded (a fixed number of tries with a
 * growing back-off), then it stands down, says so in the log and tells the user. Never an endless 5-minute Wireless-debugging on/off loop.
 */
class PairingCloseAlwaysTest {
    private val now = 10_000_000L

    private fun inputs() = Inputs(
        modeActive = true, marker = HopMarker(HopStage.ARM_SENT, 7), bootCount = 7, callBusy = false, wifiConnected = true, networkTrusted = true,
        adbdUp = true, gateRefuses = false, blocked = false, wdOnNotOurs = false, lastTryWall = 0L, nowWall = now,
    )

    private fun v(i: Inputs) = PairingClosePass.decide(i).verdict

    @Test
    fun withAdbdUpTheListenerIsClosedOnAnyNetworkAndWritesNothing() {
        val cafe = inputs().copy(wifiConnected = true, networkTrusted = false)
        val mobile = inputs().copy(wifiConnected = false, networkTrusted = false)
        for (i in listOf(cafe, mobile)) {
            val d = PairingClosePass.decide(i)
            assertEquals(Verdict.RUN, d.verdict)
            assertFalse("closing over loopback writes no Wireless debugging", d.needsWirelessDebugging)
        }
    }

    @Test
    fun aWirelessDebuggingWriteStillNeedsTrustedWifiAndTheMode() {
        assertEquals(Verdict.NETWORK, v(inputs().copy(adbdUp = false, networkTrusted = false)))
        assertEquals(Verdict.NETWORK, v(inputs().copy(adbdUp = false, wifiConnected = false)))
        assertEquals(Verdict.NOT_THIS_MODE, v(inputs().copy(adbdUp = false, modeActive = false)))
    }

    @Test
    fun theModeBeingOffNeverStopsAnOpenListenerFromBeingClosed() = assertEquals(Verdict.RUN, v(inputs().copy(modeActive = false, adbdUp = true)))

    @Test
    fun afterTheFixedNumberOfFailedClosesThePassStandsDown() {
        assertEquals(Verdict.RUN, v(inputs().copy(closeTries = PairingClosePass.MAX_TRIES - 1, lastTryWall = 0L)))
        // Round 3 (R1): stood down means the quick tries are spent; the next one is the slow try, due an hour after the last.
        assertEquals(Verdict.STOOD_DOWN, v(inputs().copy(closeTries = PairingClosePass.MAX_TRIES, lastTryWall = now - 10 * 60_000L)))
    }

    @Test
    fun theBackoffGrowsWithEachFailedTry() {
        val gaps = (0 until PairingClosePass.MAX_TRIES).map { PairingClosePass.backoffMs(it) }
        assertEquals("the first try is at once", 0L, gaps.first())
        assertEquals("growing", gaps.sorted(), gaps)
        assertTrue("the last wait is minutes, not seconds", gaps.last() >= 5 * 60_000L)
        // 1 try failed: a pass right away is held off, one after the gap runs.
        val gap = PairingClosePass.backoffMs(1)
        assertEquals(Verdict.BACKING_OFF, v(inputs().copy(closeTries = 1, lastTryWall = now - gap + 1)))
        assertEquals(Verdict.RUN, v(inputs().copy(closeTries = 1, lastTryWall = now - gap)))
    }

    @Test
    fun aNetworkChangeOrTheProcessStartShortensTheGapButNeverSkipsTheCap() {
        val i = inputs().copy(closeTries = 2, lastTryWall = now - PairingClosePass.URGENT_SPACING_MS)
        assertEquals(Verdict.BACKING_OFF, v(i))
        assertEquals(Verdict.RUN, v(i.copy(urgent = true)))
        assertEquals(Verdict.STOOD_DOWN, v(i.copy(urgent = true, closeTries = PairingClosePass.MAX_TRIES)))
    }

    @Test
    fun aWirelessDebuggingWriteIsNeverRepeatedFasterThanFiveMinutes() {
        val i = inputs().copy(adbdUp = false, closeTries = 1, lastTryWall = now - 60_000L, urgent = true)
        assertEquals("a WD on/off every few seconds is the loop the owner forbade", Verdict.BACKING_OFF, v(i))
    }

    // ---- the run: counting, standing down, the in-hop retry ----

    private fun runPass(needsWd: Boolean, steps: ScriptSteps, clock: MemClock) = runBlocking { PairingClosePass.run(needsWd, steps, clock) }

    private fun armed() = MemClock().apply { mk = HopMarker(HopStage.ARM_SENT, 7) }

    @Test
    fun aFailedCloseIsCountedAndTheMaxStandsTheListenerDownWithAToldNotice() {
        val clock = armed()
        val steps = ScriptSteps(clock).apply { closes = ArrayDeque(List(PairingClosePass.MAX_TRIES * 3) { CloseResult.FAILED }) }
        repeat(PairingClosePass.MAX_TRIES) { runPass(false, steps, clock) }
        assertEquals(PairingClosePass.MAX_TRIES, clock.tries)
        assertEquals("the user is told once, at the stand-down", 1, steps.stuckTold)
        assertTrue("the log says it", steps.said.any { it.contains("gave up") })
        assertEquals("the listener may still be open: the marker stays", HopStage.ARM_SENT, clock.mk.stage)
    }

    @Test
    fun aCloseThatWorksResetsTheCountAndWithdrawsTheNotice() {
        val clock = armed().apply { tries = PairingClosePass.MAX_TRIES }
        val steps = ScriptSteps(clock).apply { closes = ArrayDeque(listOf(CloseResult.CLOSED)) }
        runPass(false, steps, clock)
        assertEquals(0, clock.tries)
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertEquals(1, steps.stuckCleared)
    }

    @Test
    fun aCloseVetoedByACallIsNotAFailedTry() {
        val clock = armed()
        val steps = ScriptSteps(clock).apply { closes = ArrayDeque(listOf(CloseResult.BUSY)); vetoed = false }
        // the call arrives while the close waits for the lock: BUSY and the veto is up
        val callSteps = object : ScriptSteps(clock) {
            override fun closeUsb(): CloseResult { vetoed = true; return CloseResult.BUSY }
        }
        runPass(false, callSteps, clock)
        assertEquals("a call is not the close failing", 0, clock.tries)
        assertEquals(HopStage.ARM_SENT, clock.mk.stage)
        assertEquals(0, steps.stuckTold)
    }

    @Test
    fun aWirelessDebuggingThatWillNotConnectIsAFailedTryToo() {
        val clock = armed()
        val steps = ScriptSteps(clock).apply { wdConnects = false }
        runPass(true, steps, clock)
        assertEquals(1, clock.tries)
    }

    @Test
    fun theHopRetriesAFailedCloseOnceBeforeItLeavesTheListenerToThePass() {
        val clock = MemClock()
        val steps = ScriptSteps(clock).apply {
            truth = ArrayDeque(listOf(PairingRead.Found(1_000_300L)))
            closes = ArrayDeque(listOf(CloseResult.FAILED, CloseResult.CLOSED))
        }
        val out = runBlocking { PairingHop.run(PairingHop.Via.CALL_END, PairingRead.Found(100L), steps, clock) }
        assertEquals(2, steps.calls.count { it == "close" })
        assertEquals(PairingHop.Outcome.Done(moved = true), out)
        assertEquals("closed on the second try", HopStage.NONE, clock.mk.stage)
        assertEquals(0, clock.tries)
    }

    @Test
    fun aHopWhoseCloseKeepsFailingCountsOneFailedPassAndKeepsTheMarker() {
        val clock = MemClock()
        val steps = ScriptSteps(clock).apply {
            truth = ArrayDeque(listOf(PairingRead.Found(1_000_300L)))
            closes = ArrayDeque(List(5) { CloseResult.FAILED })
        }
        runBlocking { PairingHop.run(PairingHop.Via.CALL_END, PairingRead.Found(100L), steps, clock) }
        assertTrue("a bounded number of in-hop tries", steps.calls.count { it == "close" } in 2..PairingHop.HOP_CLOSE_TRIES)
        assertEquals(1, clock.tries)
        assertEquals(HopStage.ARM_SENT, clock.mk.stage)
    }

    @Test
    fun aHopWhoseListenerNeverAnsweredStillTriesTheCloseOverAFreshConnection() {
        val clock = MemClock()
        val steps = ScriptSteps(clock).apply { listenerAfterMs = Long.MAX_VALUE }
        runBlocking { PairingHop.run(PairingHop.Via.CALL_END, PairingRead.Found(100L), steps, clock) }
        assertTrue("the close is asked even though no connect worked (it connects for itself)", steps.calls.contains("close"))
    }
}
