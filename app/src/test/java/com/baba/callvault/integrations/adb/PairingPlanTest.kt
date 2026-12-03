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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #496 (design E2 §1.4): the alarm is planned from a pass that needs no connection (a tick, a join, the mode chosen, a boot). */
class PairingPlanTest {
    private val day = 24 * PairingRefreshPolicy.HOUR_MS
    private val now = 10_000_000_000_000L

    private class Clock(var last: Long?, var planned: Long = 0L) : PairingClock {
        override fun lastKeyAuthWall() = last
        override fun setLastKeyAuth(wall: Long, source: ClockSource) { last = wall }
        override fun source() = null
        override fun marker() = HopMarker(HopStage.NONE, 7)
        override fun setMarker(marker: HopMarker) {}
        override fun lastTryWall() = 0L
        override fun setLastTryWall(wall: Long) {}
        override fun ineffectiveHops() = 0
        override fun setIneffectiveHops(count: Int) {}
        override fun plannedAt() = planned
        override fun setPlannedAt(wall: Long) { planned = wall }
    }

    private class Env(val clock: PairingClock) : RefreshEnv {
        var policy = PairingRefreshPolicy.Inputs(
            modeActive = true, trigger = Trigger.ALARM, limitMs = 7 * 24 * PairingRefreshPolicy.HOUR_MS, keepPaired = KeepPairedAnswer.KEEP_LIMIT,
            stayPairedWritten = false, pairingLost = false, read = null, ineffectiveHops = 0, lastKeyAuthWall = null, nowWall = 10_000_000_000_000L,
            lastTryWall = 0L, callBusy = false, gateRefuses = false, wifiConnected = true, networkTrusted = true, blocked = false,
            wdOnNotOurs = false, wdUnknownNotOurs = false,
        )
        val rearmed = mutableListOf<Long>()
        var cancelled = 0
        override fun inputs(trigger: Trigger, read: PairingRead?) = policy.copy(trigger = trigger, read = read, lastKeyAuthWall = clock.lastKeyAuthWall())
        override fun closeInputs(): PairingClosePass.Inputs = error("not used")
        override fun readTruth(): PairingRead = error("a plan reads no connection")
        override fun nowWall() = 10_000_000_000_000L
        override fun effectiveLimitMs() = 7 * 24 * PairingRefreshPolicy.HOUR_MS
        override fun rearmAt(wall: Long) { rearmed += wall }
        override fun cancelAlarm() { cancelled++ }
        override fun say(key: String, line: SafeLine) {}
    }

    @Test
    fun aKnownStampPlansTheAlarmADayBeforeTheLimit() {
        val clock = Clock(last = now - 2 * day)
        val env = Env(clock)
        PairingRefresh.plan(env, clock)
        assertEquals(listOf(now - 2 * day + 6 * day), env.rearmed)
        assertEquals(now - 2 * day + 6 * day, clock.planned)
    }

    @Test
    fun anAbsentClockPlansASoonAlarmSoTheTruthIsReadAndJudged() {
        val clock = Clock(last = null)
        val env = Env(clock)
        PairingRefresh.plan(env, clock)
        assertEquals(listOf(now + PairingRefresh.SOON_MS), env.rearmed)
    }

    @Test
    fun anAlarmStillPendingIsLeftAlone() {
        val clock = Clock(last = now - 2 * day, planned = now + 3 * day)
        val env = Env(clock)
        PairingRefresh.plan(env, clock)
        assertTrue("a pass must not keep pushing a pending alarm out: ${env.rearmed}", env.rearmed.isEmpty())
    }

    @Test
    fun aTerminalVerdictCancelsAndForgetsThePlan() {
        val clock = Clock(last = now - 2 * day, planned = now + 3 * day)
        val env = Env(clock).apply { policy = policy.copy(modeActive = false) }
        PairingRefresh.plan(env, clock)
        assertEquals(1, env.cancelled)
        assertEquals(0L, clock.planned)
    }

    @Test
    fun aRetryVerdictPlansAnHourOut() {
        val clock = Clock(last = now - 6 * day - 2 * PairingRefreshPolicy.HOUR_MS)
        val env = Env(clock).apply { policy = policy.copy(wifiConnected = false) }
        PairingRefresh.plan(env, clock)
        assertEquals(listOf(now + PairingAlarmPlan.RETRY_MS), env.rearmed)
    }

    @Test
    fun aForcedPlanRearmsEvenWhenAnAlarmLooksPending() {
        // after a reboot, a clock change or an update the stored plan is still in the future but the alarm itself is gone
        val clock = Clock(last = now - 2 * day, planned = now + 3 * day)
        val env = Env(clock)
        PairingRefresh.plan(env, clock, force = true)
        assertEquals(listOf(now - 2 * day + 6 * day), env.rearmed)
        assertEquals(now - 2 * day + 6 * day, clock.planned)
    }

    @Test
    fun aForcedPlanWithATerminalVerdictStillCancels() {
        val clock = Clock(last = now - 2 * day, planned = now + 3 * day)
        val env = Env(clock).apply { policy = policy.copy(modeActive = false) }
        PairingRefresh.plan(env, clock, force = true)
        assertEquals(1, env.cancelled)
    }
}
