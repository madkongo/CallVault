/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.PairingRefreshPolicy.Trigger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * rf/g04-e2 round 3, general M1 (battery): a network that Android's own list does not trust is a certain skip, so the alarm must not wake the
 * phone hourly toward it. The verdict is remembered per network (hashed) for the cycle, and every skip for the network stretches the wait.
 */
class PairingNetworkSkipTest {
    private val hour = PairingRefreshPolicy.HOUR_MS
    private val day = 24 * hour
    private val t0 = 10_000_000_000_000L
    private val lastRead = t0 - 6 * day - 2 * hour // the deadline is 22 h away: inside the last day

    private class Sim(val clock: MemClock, val env: ScriptEnv)

    private fun sim(wifi: Boolean = true): Sim {
        val clock = MemClock().apply { last = lastRead; src = ClockSource.READ }
        val env = ScriptEnv(clock, t0).apply { this.wifi = wifi; preConnectRead = PairingRead.Found(lastRead) }
        return Sim(clock, env)
    }

    /** One alarm run at [Sim.env].now with a fresh set of phone steps (a new process each time, as a real alarm is). */
    private fun alarm(s: Sim, net: PairingNetworkTrust.Verdict): ScriptSteps {
        val steps = object : ScriptSteps(s.clock) { override fun nowWall() = s.env.now + nowMs }
        steps.net = net
        steps.truth = ArrayDeque(listOf(PairingRead.Found(lastRead)))
        runBlocking { PairingRefresh.run(Trigger.ALARM, s.env, steps, s.clock) }
        return steps
    }

    @Test
    fun aNetworkAndroidDoesNotListIsRememberedAndTheSecondAlarmNeverSwitchesWirelessDebuggingOn() {
        val s = sim()
        val first = alarm(s, PairingNetworkTrust.Verdict.NOT_IN_ANDROID_LIST)
        assertTrue("the first alarm had to look: ${first.calls}", first.calls.contains("wd"))
        assertEquals(1, s.clock.netSkipCount)
        val gap1 = s.env.rearmed.last() - s.env.now
        assertTrue("longer than the old hourly retry: $gap1", gap1 > hour)

        s.env.now = s.env.rearmed.last()
        val second = alarm(s, PairingNetworkTrust.Verdict.NOT_IN_ANDROID_LIST)
        assertFalse("known verdict: no Wireless-debugging switch-on, no connect: ${second.calls}", second.calls.contains("wd"))
        assertEquals(0, second.netAsked)
        assertEquals(2, s.clock.netSkipCount)
        val gap2 = s.env.rearmed.last() - s.env.now
        assertTrue("and the wait grows: $gap1 -> $gap2", gap2 > gap1)
    }

    @Test
    fun anotherNetworkIsStillLookedAt() {
        val s = sim()
        alarm(s, PairingNetworkTrust.Verdict.NOT_IN_ANDROID_LIST)
        s.env.now = s.env.rearmed.last()
        s.env.currentHash = "net-b"
        val steps = alarm(s, PairingNetworkTrust.Verdict.TRUSTED)
        assertTrue("a new network gets its own look: ${steps.calls}", steps.calls.contains("wd"))
    }

    @Test
    fun onlyAVerdictAboutTheNetworkItselfIsRemembered() {
        val unreadable = sim()
        alarm(unreadable, PairingNetworkTrust.Verdict.UNREADABLE)
        assertTrue("an unreadable look may be a bad moment, not a verdict", unreadable.clock.untrustedNetworks().isEmpty())
        val open = sim()
        alarm(open, PairingNetworkTrust.Verdict.OPEN_OR_UNKNOWN_SECURITY)
        assertEquals(setOf("net-a"), open.clock.untrustedNetworks())
    }

    @Test
    fun theMemoryIsForTheCycleOnly() {
        val c = MemClock().apply { last = 100L }
        c.rememberUntrusted("net-a")
        assertEquals(setOf("net-a"), c.untrustedNetworks())
        c.setLastKeyAuth(200L, ClockSource.READ)
        assertTrue("a new pairing time is a new cycle", c.untrustedNetworks().isEmpty())
        c.rememberUntrusted("net-b")
        c.rememberUntrusted("net-c")
        assertEquals(setOf("net-b", "net-c"), c.untrustedNetworks())
    }

    private fun wakeUpsUntilTheDeadline(s: Sim, net: PairingNetworkTrust.Verdict): List<Long> {
        val deadline = lastRead + 7 * day
        s.env.now = PairingAlarmPlan.dueAt(lastRead, 7 * day)
        val wakes = mutableListOf<Long>()
        var guard = 0
        while (guard++ < 60) {
            wakes += s.env.now
            val before = s.env.rearmed.size
            alarm(s, net)
            if (s.env.rearmed.size == before) break // no new alarm planned
            val next = s.env.rearmed.last()
            assertTrue("never planned past the deadline: ${next - deadline}", next < deadline)
            s.env.now = next
        }
        return wakes
    }

    @Test
    fun theWorstDayWakesThePhoneAtMostSevenTimes() {
        for (net in listOf(PairingNetworkTrust.Verdict.NOT_IN_ANDROID_LIST, PairingNetworkTrust.Verdict.NO_BSSID)) {
            val wakes = wakeUpsUntilTheDeadline(sim(), net)
            assertTrue("$net: ${wakes.size} wake-ups", wakes.size <= 7)
            assertTrue("$net: and it did try", wakes.size >= 2)
        }
    }

    @Test
    fun aDayWithoutWifiWakesThePhoneAtMostSevenTimesToo() {
        val wakes = wakeUpsUntilTheDeadline(sim(wifi = false), PairingNetworkTrust.Verdict.TRUSTED)
        assertTrue("${wakes.size} wake-ups", wakes.size <= 7)
    }

    @Test
    fun aHopThatWorksForgetsTheSkips() {
        val s = sim()
        alarm(s, PairingNetworkTrust.Verdict.NOT_IN_ANDROID_LIST)
        assertEquals(1, s.clock.netSkipCount)
        val steps = object : ScriptSteps(s.clock) { override fun nowWall() = s.env.now + nowMs }
        s.env.currentHash = "net-b"
        s.env.now += 2 * hour // past the hop back-off of the first try
        steps.truth = ArrayDeque(listOf(PairingRead.Found(lastRead), PairingRead.Found(s.env.now + 5)))
        runBlocking { PairingRefresh.run(Trigger.ALARM, s.env, steps, s.clock) }
        assertEquals(0, s.clock.netSkipCount)
    }
}
