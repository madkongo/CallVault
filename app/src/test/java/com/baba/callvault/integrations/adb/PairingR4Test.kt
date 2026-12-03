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
import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * rf/g04-e2 round 4 (BabApps #496): the close duty belongs to the marker, not to the mode or to Wireless debugging.
 *  - general M1 + security N1: after the stand-down nothing switches Wireless debugging on just to close (a listener can only be open while adbd is
 *    up); the close is tried when adbd is up, at the triggers, plus one Doze-safe check a day; the retries survive a change of mode; 4753 is told
 *    whenever the pass stands down, once per marker;
 *  - general M2: no pairing time and no hop possible: one dateless notice and a finite number of alarms;
 *  - L2: the "may" words say what really happened.
 */
class PairingR4Test {
    private val minute = 60_000L
    private val hour = PairingRefreshPolicy.HOUR_MS
    private val day = 24 * hour
    private val now = 10_000_000_000_000L

    private fun inputs(adbdUp: Boolean = true, tries: Int = PairingClosePass.MAX_TRIES, modeActive: Boolean = true) = Inputs(
        modeActive = modeActive, marker = HopMarker(HopStage.ARM_SENT, 7), bootCount = 7, callBusy = false, wifiConnected = true, networkTrusted = true,
        adbdUp = adbdUp, gateRefuses = false, blocked = false, wdOnNotOurs = false, lastTryWall = now - 2 * hour, nowWall = now, closeTries = tries,
    )

    private fun v(i: Inputs) = PairingClosePass.decide(i)

    // ---- M1 / N1: no Wireless-debugging toggle after the stand-down ----

    @Test
    fun aStoodDownPassWithAdbdDownNeverAsksForAWirelessDebuggingSwitchOn() {
        for (mode in listOf(true, false)) {
            for (urgent in listOf(true, false)) {
                val d = v(inputs(adbdUp = false, modeActive = mode).copy(urgent = urgent, lastTryWall = 0L))
                assertEquals("mode=$mode urgent=$urgent", Verdict.ADBD_DOWN, d.verdict)
                assertFalse(d.needsWirelessDebugging)
            }
        }
    }

    @Test
    fun aStoodDownPassWithAdbdUpStillClosesOverLoopbackWhateverTheMode() {
        val d = v(inputs(adbdUp = true, modeActive = false))
        assertEquals(Verdict.RUN, d.verdict)
        assertFalse(d.needsWirelessDebugging)
    }

    private fun armed(tries: Int, lastTry: Long = now - 2 * hour) = MemClock().apply { mk = HopMarker(HopStage.ARM_SENT, 7); this.tries = tries; tried = lastTry }

    private fun pass(clock: MemClock, closeIn: Inputs, closes: List<CloseResult> = emptyList()): Pair<ScriptEnv, ScriptSteps> {
        val env = ScriptEnv(clock, now).apply { this.closeIn = closeIn }
        val steps = object : ScriptSteps(clock) { override fun nowWall() = now + nowMs }
        steps.closes = ArrayDeque(closes)
        runBlocking { PairingRefresh.closeOnly(env, steps, clock) }
        return env to steps
    }

    @Test
    fun aStoodDownPassWithAdbdDownDoesNotWakeTheWirelessDebuggingSwitchAndChecksOnceADay() {
        val clock = armed(PairingClosePass.MAX_TRIES)
        val (env, steps) = pass(clock, inputs(adbdUp = false))
        assertFalse("no Wireless debugging on, no connect, no close: ${steps.calls}", steps.calls.any { it == "wd" || it == "close" || it == "connect" })
        assertEquals("one Doze-safe check, a day away, not an hourly wake-up", listOf(now + day), env.rearmed)
        assertEquals("the marker stays: the duty is the marker's", HopStage.ARM_SENT, clock.mk.stage)
    }

    @Test
    fun aStoodDownPassWithAdbdUpButNotDueAlsoWaitsForTheDailyCheck() {
        val clock = armed(PairingClosePass.MAX_TRIES, lastTry = now - 10 * minute)
        val (env, steps) = pass(clock, inputs(adbdUp = true).copy(lastTryWall = now - 10 * minute))
        assertFalse(steps.calls.contains("close"))
        assertEquals(listOf(now + day), env.rearmed)
    }

    @Test
    fun aModeChangedAwayNeverDropsTheRetry() {
        // The mode was left between the hop and the close: adbd up closes at once, adbd down keeps the daily check (before the stand-down too).
        val up = armed(1, lastTry = 0L)
        val (_, upSteps) = pass(up, inputs(adbdUp = true, tries = 1, modeActive = false).copy(lastTryWall = 0L), listOf(CloseResult.CLOSED))
        assertTrue("closed with the mode off: ${upSteps.calls}", upSteps.calls.contains("close"))
        assertEquals(HopStage.NONE, up.mk.stage)

        val down = armed(1, lastTry = 0L)
        val (env, steps) = pass(down, inputs(adbdUp = false, tries = 1, modeActive = false).copy(lastTryWall = 0L))
        assertFalse("never a Wireless-debugging write outside the mode: ${steps.calls}", steps.calls.contains("wd"))
        assertEquals("the retry is not dropped", listOf(now + day), env.rearmed)
    }

    @Test
    fun theAlarmRouteForAnInactiveModeStillRunsTheClosePass() {
        assertEquals(DuringCallsWd.AlarmRoute.REFRESH, DuringCallsWd.alarmRoute(modeActive = true))
        assertEquals("the alarm is the marker's too", DuringCallsWd.AlarmRoute.CLOSE_ONLY, DuringCallsWd.alarmRoute(modeActive = false))
    }

    @Test
    fun theWorstDayAfterTheStandDownIsOneCheck() {
        // Simulate three days of triggers and alarms with adbd down: only the daily alarm ever fires.
        val clock = armed(PairingClosePass.MAX_TRIES)
        var t = now
        var wakes = 0
        var wdWrites = 0
        repeat(5) {
            val env = ScriptEnv(clock, t).apply { closeIn = inputs(adbdUp = false).copy(nowWall = t) }
            val steps = object : ScriptSteps(clock) { override fun nowWall() = t + nowMs }
            runBlocking { PairingRefresh.closeOnly(env, steps, clock) }
            wdWrites += steps.calls.count { it == "wd" }
            wakes++
            t = env.rearmed.last()
        }
        assertEquals(0, wdWrites)
        assertEquals("five wake-ups over five days", 5 * day, t - now)
        assertEquals(5, wakes)
    }

    // ---- 4753: told whenever the pass stands down, once per marker ----

    @Test
    fun theUserIsToldAtTheFirstStoodDownPassEvenWhenTheCounterIsNotExactlyFour() {
        val clock = armed(PairingClosePass.MAX_TRIES + 3)
        val (_, steps) = pass(clock, inputs(adbdUp = true, tries = PairingClosePass.MAX_TRIES + 3), List(3) { CloseResult.FAILED })
        assertEquals(1, steps.stuckTold)
        assertTrue(clock.stuckToldFlag)
    }

    @Test
    fun nothingIsToldWhileAdbdIsDownAndNothingWasToldBefore() {
        // Round 5 (security LOW): "a port is open" is not true while adbd is down; the notice comes from the failed close itself.
        val clock = armed(PairingClosePass.MAX_TRIES)
        val (_, steps) = pass(clock, inputs(adbdUp = false))
        assertEquals(0, steps.stuckTold)
    }

    @Test
    fun theNoticeIsNotRepeatedWithinOneMarker() {
        val clock = armed(PairingClosePass.MAX_TRIES)
        val first = pass(clock, inputs(adbdUp = true), List(3) { CloseResult.FAILED }).second
        val second = pass(clock, inputs(adbdUp = false)).second
        assertEquals(1, first.stuckTold)
        assertEquals(0, second.stuckTold)
    }

    @Test
    fun aClosedListenerWithdrawsTheNoticeAndForgetsItWasTold() {
        val clock = armed(PairingClosePass.MAX_TRIES).apply { stuckToldFlag = true }
        val (_, steps) = pass(clock, inputs(adbdUp = true), listOf(CloseResult.CLOSED))
        assertEquals(1, steps.stuckCleared)
        assertFalse(clock.stuckToldFlag)
    }

    @Test
    fun aMarkerThatEndsByARebootWithdrawsTheNoticeToo() {
        val clock = armed(PairingClosePass.MAX_TRIES).apply { stuckToldFlag = true }
        val (_, steps) = pass(clock, inputs(adbdUp = false).copy(bootCount = 8))
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertEquals(1, steps.stuckCleared)
        assertFalse(clock.stuckToldFlag)
    }

    @Test
    fun aNewHopStartsANewMarkerThatMayBeToldAgain() {
        val clock = MemClock().apply { last = now - 6 * day - 2 * hour; src = ClockSource.READ; stuckToldFlag = true }
        val env = ScriptEnv(clock, now).apply { preConnectRead = PairingRead.Found(now - 6 * day - 2 * hour) }
        val steps = object : ScriptSteps(clock) { override fun nowWall() = now + nowMs }
        steps.truth = ArrayDeque(listOf(PairingRead.Found(now - 6 * day - 2 * hour)))
        runBlocking { PairingRefresh.run(Trigger.ALARM, env, steps, clock) }
        assertTrue("the hop fired: ${steps.calls}", steps.calls.contains("fire"))
        assertFalse(clock.stuckToldFlag)
    }

    // ---- M2: no clock and no hop possible ----

    private fun noClockWorld(): Triple<MemClock, ScriptEnv, () -> Unit> {
        val clock = MemClock()
        val env = ScriptEnv(clock, now).apply { preConnectRead = PairingRead.Unreadable(PairingRead.Why.BINARY_KEYSTORE) }
        val alarm = {
            val steps = object : ScriptSteps(clock) { override fun nowWall() = env.now + nowMs }
            steps.net = PairingNetworkTrust.Verdict.NOT_IN_ANDROID_LIST
            runBlocking { PairingRefresh.run(Trigger.ALARM, env, steps, clock) }
        }
        return Triple(clock, env, alarm)
    }

    @Test
    fun noClockAndNoHopPossibleTellsTheUserOnceWithoutADate() {
        val (_, env, alarm) = noClockWorld()
        alarm()
        assertEquals(1, env.undatedNotices)
        assertTrue("no dated notice without a date", env.noticeDeadlines.isEmpty())
        var guard = 0
        while (env.rearmed.isNotEmpty() && guard++ < 10 && env.cancelled == 0) { env.now = env.rearmed.last(); alarm() }
        assertEquals("never twice", 1, env.undatedNotices)
    }

    @Test
    fun noClockAndNoHopPossibleStopsRetryingAfterAFewSkipsAndSaysSo() {
        val (clock, env, alarm) = noClockWorld()
        var wakes = 0
        while (wakes < 40) {
            val before = env.rearmed.size
            alarm()
            wakes++
            if (env.rearmed.size == before) break
            env.now = env.rearmed.last()
        }
        assertTrue("a finite number of alarms, not an endless 8 h: $wakes", wakes <= 6)
        assertTrue("the stop is logged: ${env.said}", env.said.any { it.startsWith("no-clock-gave-up|") })
        assertNull(clock.lastKeyAuthWall())
    }

    @Test
    fun aDatelessNoticeIsNotPostedFromAPlanWithoutAnAttempt() {
        val clock = MemClock()
        val env = ScriptEnv(clock, now).apply { wifi = false }
        PairingRefresh.plan(env, clock)
        assertEquals("nothing was tried: nothing to tell yet", 0, env.undatedNotices)
    }

    // ---- L2: the "may" words ----

    @Test
    fun aSkipAfterAStampOfOursSaysNoRefreshRanAndAnUnconfirmedHopSaysItCouldNotBeConfirmed() {
        val deadlineSoon = now - 6 * day - 2 * hour
        val skipped = MemClock().apply { last = deadlineSoon; src = ClockSource.STAMPED }
        val skipEnv = ScriptEnv(skipped, now).apply { gate = true; preConnectRead = PairingRead.Unreadable(PairingRead.Why.BINARY_KEYSTORE) }
        runBlocking { PairingRefresh.run(Trigger.ALARM, skipEnv, ScriptSteps(skipped), skipped) }
        assertEquals(listOf(NoticeKind.MAY_NOT_REFRESHED), skipEnv.noticeKinds)

        val unconfirmed = MemClock().apply { last = deadlineSoon; src = ClockSource.HOP_UNCONFIRMED }
        val unEnv = ScriptEnv(unconfirmed, now).apply { gate = true; preConnectRead = PairingRead.Unreadable(PairingRead.Why.BINARY_KEYSTORE) }
        runBlocking { PairingRefresh.run(Trigger.ALARM, unEnv, ScriptSteps(unconfirmed), unconfirmed) }
        assertEquals(listOf(NoticeKind.MAY_UNCONFIRMED), unEnv.noticeKinds)
    }

    @Test
    fun aReadClockStillPostsTheExactNotice() {
        val c = MemClock().apply { last = now - 6 * day - 2 * hour; src = ClockSource.READ }
        val env = ScriptEnv(c, now).apply { gate = true; preConnectRead = PairingRead.Found(now - 6 * day - 2 * hour) }
        runBlocking { PairingRefresh.run(Trigger.ALARM, env, ScriptSteps(c), c) }
        assertEquals(listOf(NoticeKind.EXACT), env.noticeKinds)
    }

    // ---- the 4753 wording ----

    private fun english(): String {
        val dir = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "app/src/main/res/values/strings_g04e2.xml").exists() }
        return File(dir, "app/src/main/res/values/strings_g04e2.xml").readText()
    }

    private fun stuckText(): String = Regex("""name="g04e2_listener_stuck_text">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL).find(english())!!.groupValues[1]

    @Test
    fun theStuckNoticeSaysRestartFirstAndNeverPromisesThatTurningWirelessDebuggingOffCloses() {
        val text = stuckText()
        val restart = text.indexOf("restart", ignoreCase = true)
        val wd = text.indexOf("Wireless debugging", ignoreCase = true)
        assertTrue("restart is advised: $text", restart >= 0)
        assertTrue("restart comes first: $text", wd < 0 || restart < wd)
        assertTrue("any Wireless debugging advice is hedged: $text", wd < 0 || text.contains("may not", ignoreCase = true))
    }
}
