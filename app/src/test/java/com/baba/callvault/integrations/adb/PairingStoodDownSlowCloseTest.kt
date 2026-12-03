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
 * rf/g04-e2 round 3, security R1: after the four quick tries the close pass stands down, but a listener that may still be open is never given up
 * on. It keeps one slow bounded try an hour (and one on a network change, screen-on or process start, at most every five minutes) until it is
 * closed; the notice (told once) says how to close it by hand.
 */
class PairingStoodDownSlowCloseTest {
    private val minute = 60_000L
    private val now = 10_000_000_000_000L

    private fun inputs(adbdUp: Boolean = true) = Inputs(
        modeActive = true, marker = HopMarker(HopStage.ARM_SENT, 7), bootCount = 7, callBusy = false, wifiConnected = true, networkTrusted = true,
        adbdUp = adbdUp, gateRefuses = false, blocked = false, wdOnNotOurs = false, lastTryWall = now - 10 * minute, nowWall = now,
        closeTries = PairingClosePass.MAX_TRIES,
    )

    private fun v(i: Inputs) = PairingClosePass.decide(i).verdict

    @Test
    fun aStoodDownPassTriesAgainAfterAnHourAndNotBefore() {
        assertEquals(Verdict.STOOD_DOWN, v(inputs().copy(lastTryWall = now - 59 * minute)))
        assertEquals(Verdict.RUN, v(inputs().copy(lastTryWall = now - 60 * minute)))
    }

    @Test
    fun aNetworkChangeScreenOnOrProcessStartAsksAfterFiveMinutesNotSooner() {
        assertEquals(Verdict.STOOD_DOWN, v(inputs().copy(urgent = true, lastTryWall = now - 4 * minute)))
        assertEquals(Verdict.RUN, v(inputs().copy(urgent = true, lastTryWall = now - 5 * minute)))
    }

    @Test
    fun theSlowTryAnswersToACallAndToTheGatesLikeAnyOther() {
        assertEquals(Verdict.CALL, v(inputs().copy(callBusy = true, lastTryWall = 0L)))
        val down = inputs(adbdUp = false).copy(lastTryWall = 0L)
        assertEquals(Verdict.RUN, v(down))
        assertTrue("a Wireless-debugging switch-on is needed with adbd down", PairingClosePass.decide(down).needsWirelessDebugging)
        assertEquals(Verdict.NETWORK, v(down.copy(networkTrusted = false)))
    }

    private fun armed(tries: Int, lastTry: Long) = MemClock().apply { mk = HopMarker(HopStage.ARM_SENT, 7); this.tries = tries; tried = lastTry }

    private fun pass(clock: MemClock, closes: List<CloseResult>): Pair<ScriptEnv, ScriptSteps> {
        val env = ScriptEnv(clock, now)
        val steps = object : ScriptSteps(clock) { override fun nowWall() = now + nowMs }
        steps.closes = ArrayDeque(closes)
        runBlocking { PairingRefresh.closeOnly(env, steps, clock) }
        return env to steps
    }

    @Test
    fun theSlowTryCloseTheListenerAndWithdrawsTheNotice() {
        val clock = armed(PairingClosePass.MAX_TRIES, now - 61 * minute)
        val (_, steps) = pass(clock, listOf(CloseResult.CLOSED))
        assertTrue(steps.calls.contains("close"))
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertEquals(0, clock.tries)
        assertEquals(1, steps.stuckCleared)
    }

    @Test
    fun aFailedSlowTryIsNotToldAgainAndPlansTheNextOneAnHourAfterIt() {
        val clock = armed(PairingClosePass.MAX_TRIES, now - 61 * minute)
        val (env, steps) = pass(clock, List(3) { CloseResult.FAILED })
        assertEquals("still open: the marker stays", HopStage.ARM_SENT, clock.mk.stage)
        assertEquals("the user was told at the stand-down, once", 0, steps.stuckTold)
        assertEquals("the next slow try is an hour after this one began: ${env.rearmed}", listOf(clock.tried + 60 * minute), env.rearmed)
    }

    @Test
    fun aStoodDownPassThatIsNotYetDuePlansItsAlarmAtTheSlowTryAndNotAtTheRefresh() {
        val clock = armed(PairingClosePass.MAX_TRIES, now - 10 * minute).apply { last = now - 2 * 24 * 3_600_000L; src = ClockSource.READ }
        val (env, steps) = pass(clock, emptyList())
        assertFalse("nothing is tried before it is due", steps.calls.contains("close"))
        assertEquals(listOf(now - 10 * minute + 60 * minute), env.rearmed)
    }

    @Test
    fun theUserIsToldOnceAtTheStandDownEvenThoughTheTriesGoOn() {
        val clock = armed(PairingClosePass.MAX_TRIES - 1, 0L)
        val steps = ScriptSteps(clock).apply { closes = ArrayDeque(List(12) { CloseResult.FAILED }) }
        repeat(3) { runBlocking { PairingClosePass.run(false, steps, clock) } }
        assertEquals(1, steps.stuckTold)
        assertTrue(clock.tries > PairingClosePass.MAX_TRIES)
    }
}
