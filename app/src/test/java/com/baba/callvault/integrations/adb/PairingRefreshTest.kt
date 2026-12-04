/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #496: the orchestration (design E2 §1.3, §1.4, round 3 M2). Reads, rules, the hop or the close pass, and the alarm that follows.
 * Fakes only; the hop and the close pass have their own tests.
 */
class PairingRefreshTest {
    private val day = 24 * PairingRefreshPolicy.HOUR_MS
    private val now = 10_000_000_000_000L

    private class Clock : PairingClock {
        var last: Long? = null
        var src: ClockSource? = null
        var mk = HopMarker(HopStage.NONE, 7)
        var tried = 0L
        var ineffective = 0
        var noticed = 0L
        var offer = false
        override fun noticeFor() = noticed
        override fun setNoticeFor(last: Long) { noticed = last }
        override fun offerPending() = offer
        override fun setOfferPending(pending: Boolean) { offer = pending }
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

    private class Steps(val clock: PairingClock, val nowWall: Long) : HopSteps {
        val calls = mutableListOf<String>()
        var truthAfter: PairingRead = PairingRead.Found(Long.MAX_VALUE / 2)

        /** What the alarm reads right after it connects (round 2 H1); the proof read after the fire is [truthAfter]. */
        var firstRead: PairingRead? = null
        override fun vetoed() = false
        override fun elapsedMs() = 0L
        override fun nowWall() = nowWall
        override fun bootCount() = 7
        override suspend fun pause(ms: Long) {}
        override fun connectViaWirelessDebugging(): Boolean { calls += "wd"; return true }
        override fun fireTcpip(): FireResult { calls += "fire"; return FireResult.FIRED }
        override fun connectLoopbackOnce(): Boolean { calls += "connect"; return true }
        override fun recorderState(): RecorderState { calls += "recorder"; return RecorderState.ALIVE }
        override fun readTruth(): PairingRead { calls += "read"; val f = firstRead; firstRead = null; return f ?: truthAfter }
        override fun closeUsb(): CloseResult { calls += "close"; return CloseResult.CLOSED }
        override fun awaitAdbdBack(): Boolean { calls += "adbd-back"; return true }
        override fun finishGate() {}
        override fun relaunchRecorder(): Relaunch { calls += "relaunch"; return Relaunch.Back(1) }
        override fun askRecovery() {}
        override fun releaseWirelessDebugging() { calls += "release-wd" }
        override fun say(line: SafeLine) {}
    }

    private class Env(var read: PairingRead, val clock: PairingClock) : RefreshEnv {
        var policy = PairingRefreshPolicy.Inputs(
            modeActive = true, trigger = Trigger.ALARM, limitMs = 7 * 24 * PairingRefreshPolicy.HOUR_MS, keepPaired = KeepPairedAnswer.KEEP_LIMIT,
            stayPairedWritten = false, pairingLost = false, read = null, ineffectiveHops = 0, lastKeyAuthWall = null, nowWall = 10_000_000_000_000L,
            lastTryWall = 0L, callBusy = false, gateRefuses = false, wifiConnected = true, networkTrusted = true, blocked = false,
            wdOnNotOurs = false, wdUnknownNotOurs = false,
        )
        var close = PairingClosePass.Inputs(
            modeActive = true, marker = HopMarker(HopStage.ARM_SENT, 7), bootCount = 7, callBusy = false, wifiConnected = true, networkTrusted = true,
            adbdUp = true, gateRefuses = false, blocked = false, wdOnNotOurs = false, lastTryWall = 0L, nowWall = 10_000_000_000_000L,
        )
        val rearmed = mutableListOf<Long>()
        var cancelled = 0
        val said = mutableListOf<String>()
        val noticeDeadlines = mutableListOf<Long>()
        var noticeCleared = 0
        override fun postNotice(deadlineWall: Long, kind: NoticeKind) { noticeDeadlines += deadlineWall }
        override fun clearNotice() { noticeCleared++ }
        var limit = 7 * 24 * PairingRefreshPolicy.HOUR_MS
        override fun inputs(trigger: Trigger, read: PairingRead?) = policy.copy(trigger = trigger, read = read, ineffectiveHops = clock.ineffectiveHops(), lastKeyAuthWall = clock.lastKeyAuthWall())
        override fun closeInputs() = close.copy(marker = clock.marker())
        override fun readTruth() = read
        override fun nowWall() = 10_000_000_000_000L
        override fun effectiveLimitMs() = limit
        var rearmThrows = false
        override fun rearmAt(wall: Long) { if (rearmThrows) throw IllegalStateException("alarm refused"); rearmed += wall }
        override fun cancelAlarm() { cancelled++ }
        override fun say(key: String, line: SafeLine) { said += key + "|" + line.render() }
    }

    private fun go(trigger: Trigger, read: PairingRead, setup: (Env, Steps, Clock) -> Unit = { _, _, _ -> }): Triple<Env, Steps, Clock> {
        val clock = Clock()
        val env = Env(read, clock)
        val steps = Steps(clock, now)
        setup(env, steps, clock)
        runBlocking { PairingRefresh.run(trigger, env, steps, clock) }
        return Triple(env, steps, clock)
    }

    private val dueRead get() = PairingRead.Found(now - 6 * day - 2 * PairingRefreshPolicy.HOUR_MS)

    @Test
    fun aDuePairingRunsTheHopAndRearmsAtTheNewDueTime() {
        val (env, steps, clock) = go(Trigger.ALARM, dueRead) { _, s, _ -> s.firstRead = dueRead; s.truthAfter = PairingRead.Found(now) }
        assertTrue(steps.calls.contains("fire"))
        assertEquals(now, clock.last)
        assertEquals(listOf(now + 6 * day), env.rearmed)
    }

    @Test
    fun aVerdictThatMayClearRearmsInAnHourAndSendsNothing() {
        val (env, steps, _) = go(Trigger.ALARM, dueRead) { e, _, _ -> e.policy = e.policy.copy(wifiConnected = false) }
        assertFalse(steps.calls.contains("fire"))
        assertEquals(listOf(now + PairingAlarmPlan.RETRY_MS), env.rearmed)
        assertTrue(env.said.any { it.startsWith("skip-NETWORK") })
    }

    @Test
    fun aNotDuePairingRearmsAtItsDueTimeWithoutAHop() {
        val fresh = PairingRead.Found(now - 2 * day)
        val (env, steps, _) = go(Trigger.CALL_END, fresh)
        assertFalse(steps.calls.contains("fire"))
        assertEquals(listOf(now - 2 * day + 6 * day), env.rearmed)
    }

    @Test
    fun aUserWhoWasNeverAskedGetsNoHopAndNoAlarm() {
        val (env, steps, _) = go(Trigger.ALARM, dueRead) { e, _, _ -> e.policy = e.policy.copy(keepPaired = KeepPairedAnswer.NOT_ASKED) }
        assertFalse(steps.calls.contains("fire"))
        assertTrue(env.rearmed.isEmpty())
    }

    @Test
    fun aTerminalVerdictCancelsAnyEarlierAlarm() {
        val (env, _, _) = go(Trigger.ALARM, PairingRead.NoEntry)
        assertEquals(1, env.cancelled)
        assertTrue(env.rearmed.isEmpty())
    }

    @Test
    fun anUnverifiedHopUsesOurStampAndRearmsAtItsDueTime() {
        val (env, _, _) = go(Trigger.ALARM, dueRead) { _, s, _ -> s.truthAfter = PairingRead.Unreadable(PairingRead.Why.TIMED_OUT) }
        // unreadable proof is "done, unverified": our stamp (now) is the clock
        assertEquals(listOf(now + 6 * day), env.rearmed)
    }

    @Test
    fun anIneffectiveHopIsRetriedInAnHourThenStops() {
        val (env, _, clock) = go(Trigger.ALARM, dueRead) { _, s, _ -> s.truthAfter = dueRead }
        assertEquals(1, clock.ineffective)
        assertEquals(listOf(now + PairingAlarmPlan.RETRY_MS), env.rearmed)
    }

    @Test
    fun theSameVerdictIsSaidOncePerKey() {
        val (env, _, _) = go(Trigger.ALARM, dueRead) { e, _, _ -> e.policy = e.policy.copy(blocked = true) }
        assertEquals(1, env.said.count { it.startsWith("skip-BLOCKED") })
    }

    // ---- leftover listener (C+) ----

    @Test
    fun aListenerLeftOpenIsClosedFirstAtCallEndAndSaidAsAResidual() {
        val (env, steps, clock) = go(Trigger.CALL_END, dueRead) { _, _, c -> c.mk = HopMarker(HopStage.ARM_SENT, 7) }
        assertTrue(steps.calls.contains("close"))
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertTrue(env.said.any { it.contains("stayed open for a call") })
        assertFalse("the pass that closed does not also open a new one", steps.calls.contains("fire"))
    }

    @Test
    fun aMarkerOfAnotherBootIsClearedWithoutAnyAdbdRestart() {
        val (env, steps, clock) = go(Trigger.ALARM, dueRead) { e, _, c -> c.mk = HopMarker(HopStage.ARM_SENT, 6); e.policy = e.policy.copy(wifiConnected = false) }
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertFalse(steps.calls.contains("close"))
        assertTrue(env.said.any { it.contains("earlier boot") })
    }

    @Test
    fun aClosePassThatTheRulesRefuseLeavesTheMarkerAndRunsNoHop() {
        val (env, steps, clock) = go(Trigger.ALARM, dueRead) { e, _, c -> c.mk = HopMarker(HopStage.ARM_SENT, 7); e.close = e.close.copy(networkTrusted = false, adbdUp = false) }
        assertEquals(HopStage.ARM_SENT, clock.mk.stage)
        assertFalse(steps.calls.contains("close"))
        assertFalse("never a new hop while one is still open", steps.calls.contains("fire"))
        assertTrue(env.said.any { it.startsWith("close-NETWORK") })
    }

    // ---- the warning layer (BabApps #496, round 1b) ----

    private val lastDayRead get() = PairingRead.Found(now - 6 * day - 12 * PairingRefreshPolicy.HOUR_MS)

    @Test
    fun aDeclinerWhoseRefreshIsBlockedInTheLastDayIsToldOnceAndTheQuestionIsOfferedAgain() {
        val (env, _, clock) = go(Trigger.ALARM, lastDayRead) { e, _, _ -> e.policy = e.policy.copy(blocked = true) }
        assertEquals(listOf(now - 6 * day - 12 * PairingRefreshPolicy.HOUR_MS + 7 * day), env.noticeDeadlines)
        assertEquals(now - 6 * day - 12 * PairingRefreshPolicy.HOUR_MS, clock.noticed)
        assertTrue(clock.offer)
    }

    @Test
    fun theSameCycleIsNotToldTwice() {
        val (env, _, _) = go(Trigger.ALARM, lastDayRead) { e, _, c ->
            e.policy = e.policy.copy(blocked = true)
            c.noticed = now - 6 * day - 12 * PairingRefreshPolicy.HOUR_MS
        }
        assertTrue(env.noticeDeadlines.isEmpty())
    }

    @Test
    fun noWarningBeforeTheLastDay() {
        val (env, _, clock) = go(Trigger.ALARM, PairingRead.Found(now - 2 * day)) { e, _, _ -> e.policy = e.policy.copy(blocked = true) }
        assertTrue(env.noticeDeadlines.isEmpty())
        assertFalse(clock.offer)
    }

    @Test
    fun aRefreshThatRanAndFailedInTheLastDayIsToldToo() {
        val (env, _, _) = go(Trigger.ALARM, lastDayRead) { _, s, _ -> s.truthAfter = lastDayRead }
        assertEquals(1, env.noticeDeadlines.size)
    }

    @Test
    fun aRefreshThatWorkedClearsTheNotice() {
        val (env, _, _) = go(Trigger.ALARM, dueRead) { _, s, _ -> s.firstRead = dueRead; s.truthAfter = PairingRead.Found(now) }
        assertEquals(1, env.noticeCleared)
        assertTrue(env.noticeDeadlines.isEmpty())
    }

    @Test
    fun aUserNeverAskedIsToldInTheLastDayToo() {
        val (env, _, _) = go(Trigger.ALARM, lastDayRead) { e, _, _ -> e.policy = e.policy.copy(keepPaired = KeepPairedAnswer.NOT_ASKED) }
        assertEquals(1, env.noticeDeadlines.size)
    }

    // ---- G04-E2 r5 (rows 276, 277) ----

    @Test
    fun aClosePassThatFindsTheGateBusyPlansTheRetryInFiveMinutes() {
        val clock = Clock().also { it.mk = HopMarker(HopStage.ARM_SENT, 7) }
        val env = Env(PairingRead.NoEntry, clock)
        PairingRefresh.replanAfterBusyGate(env, clock)
        assertEquals(listOf(now + PairingClosePass.RETRY_ALARM_MS), env.rearmed)
    }

    @Test
    fun aBusyGateWithNothingToCloseSetsNoAlarm() {
        val clock = Clock()
        val env = Env(PairingRead.NoEntry, clock)
        PairingRefresh.replanAfterBusyGate(env, clock)
        assertTrue(env.rearmed.isEmpty())
    }

    @Test
    fun aHopCancelledInTheMiddlePlansTheCloseRetryAndThenTheCancellationGoesOn() {
        val clock2 = Clock()
        val env2 = Env(dueRead, clock2)
        val cancelling = object : HopSteps by Steps(clock2, now) {
            override fun vetoed(): Boolean = throw kotlinx.coroutines.CancellationException("worker stopped")
            override fun readTruth(): PairingRead = dueRead
        }
        var thrown = false
        try {
            runBlocking { PairingRefresh.run(Trigger.ALARM, env2, cancelling, clock2) }
        } catch (e: kotlinx.coroutines.CancellationException) { thrown = true }
        assertTrue("the cancellation is not swallowed", thrown)
        assertEquals("the retry was planned before it went on", listOf(now + PairingAlarmPlan.RETRY_MS), env2.rearmed)
    }

    @Test
    fun onlyASwitchChangeCloseThatFindsAdbdNotRunningLooksAgainOnce() {
        val r = PairingRefreshRunner
        assertTrue(r.shouldRecheckClose(PairingRefreshRunner.CloseTrigger.SWITCH_CHANGED, AdbdState.STOPPED, markerStillSet = true))
        assertTrue(r.shouldRecheckClose(PairingRefreshRunner.CloseTrigger.SWITCH_CHANGED, AdbdState.UNKNOWN, markerStillSet = true))
        assertFalse(r.shouldRecheckClose(PairingRefreshRunner.CloseTrigger.SWITCH_CHANGED, AdbdState.RUNNING, markerStillSet = true))
        assertFalse(r.shouldRecheckClose(PairingRefreshRunner.CloseTrigger.SWITCH_CHANGED, AdbdState.STOPPED, markerStillSet = false))
        assertFalse("the look itself never asks for another", r.shouldRecheckClose(PairingRefreshRunner.CloseTrigger.RECHECK, AdbdState.STOPPED, markerStillSet = true))
        assertFalse(r.shouldRecheckClose(PairingRefreshRunner.CloseTrigger.PASS, AdbdState.STOPPED, markerStillSet = true))
    }

    @Test
    fun aFailedRetryPlanAfterACancellationIsSaidAndTheCancellationStillGoesOn() {
        val clock2 = Clock()
        val env2 = Env(dueRead, clock2).also { it.rearmThrows = true }
        val cancelling = object : HopSteps by Steps(clock2, now) {
            override fun vetoed(): Boolean = throw kotlinx.coroutines.CancellationException("worker stopped")
            override fun readTruth(): PairingRead = dueRead
        }
        var thrown: Throwable? = null
        try { runBlocking { PairingRefresh.run(Trigger.ALARM, env2, cancelling, clock2) } } catch (e: Throwable) { thrown = e }
        assertTrue("the cancellation is not replaced", thrown is kotlinx.coroutines.CancellationException)
        assertTrue(env2.said.toString(), env2.said.any { it.startsWith("replan-failed") })
    }
}
