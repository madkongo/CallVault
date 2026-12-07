/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.StoppedReturnPolicy.Input
import com.baba.callvault.server.StoppedReturnPolicy.Verdict
import com.baba.callvault.system.health.OemKillText.ExitCause
import com.baba.callvault.system.health.OemKillText.Feature
import com.baba.callvault.system.health.OemKillText.Maker
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #533 design 2.3: every row of the stopped-app table, and the day cap and bounce arithmetic. */
class StoppedReturnPolicyTest {

    private val smart = ExitCause.OemAuto(Maker.HONOR_HUAWEI, Feature.SMART_CLEAN)

    private fun v(
        stoppedNow: Boolean? = true, atDeath: Boolean? = true, exit: ExitCause? = smart, exitReadable: Boolean = true,
        newerUser: Boolean = false, returns24h: Int = 0,
    ) = StoppedReturnPolicy.verdict(Input(atDeath, stoppedNow, exit, exitReadable, newerUser, returns24h))

    @Test
    fun `row 1 not stopped goes on to today's rules`() = assertEquals(Verdict.NOT_STOPPED, v(stoppedNow = false))

    @Test
    fun `row 2 stopped state unreadable leaves the app and says unknown`() = assertEquals(Verdict.STOPPED_UNKNOWN, v(stoppedNow = null))

    @Test
    fun `row 3 a user unknown or update cause leaves it stopped`() {
        assertEquals(Verdict.STOPPED_BY_USER, v(exit = ExitCause.User("settings")))
        assertEquals(Verdict.STOPPED_BY_USER, v(exit = ExitCause.Unknown("k")))
        assertEquals(Verdict.STOPPED_BY_USER, v(exit = ExitCause.Update))
        assertEquals(Verdict.STOPPED_BY_USER, v(exit = ExitCause.Background))
    }

    @Test
    fun `row 4 an exit that could not be read or found leaves it stopped and logs why`() {
        assertEquals(Verdict.STOPPED_CAUSE_UNKNOWN, v(exit = null, exitReadable = false))
        assertEquals(Verdict.STOPPED_CAUSE_UNKNOWN, v(exit = null, exitReadable = true))
    }

    @Test
    fun `row 5 phone cleaner with the flag set at the death returns`() {
        assertEquals(Verdict.RETURN_AFTER_OEM, v())
        assertEquals(Verdict.RETURN_AFTER_OEM, v(exit = ExitCause.Memory(Maker.HONOR_HUAWEI, Feature.LOW_MEM)))
    }

    @Test
    fun `row 6 the flag came after the kill so someone stopped the dead app and it is respected`() =
        assertEquals(Verdict.STOPPED_AFTER_KILL, v(atDeath = false))

    @Test
    fun `row 7 the death-time read failed so the phone's cause is trusted`() = assertEquals(Verdict.RETURN_AFTER_OEM, v(atDeath = null))

    @Test
    fun `row 8 a newer user stop after the kill is respected`() = assertEquals(Verdict.STOPPED_BY_USER, v(newerUser = true))

    @Test
    fun `row 9 a Recents clean gesture returns, decision D1`() {
        assertEquals(Verdict.RETURN_AFTER_OEM, v(exit = ExitCause.OemGesture(Maker.XIAOMI, Feature.ONE_KEY_CLEAN)))
    }

    @Test
    fun `row 10 the sixth return in 24 hours is the last and the seventh is the cap`() {
        assertEquals(Verdict.RETURN_AFTER_OEM, v(returns24h = 5))
        assertEquals(Verdict.CAP_DAY, v(returns24h = 6))
        assertEquals(Verdict.CAP_DAY, v(returns24h = 9))
    }

    @Test
    fun `a user cause is respected even over the cap`() = assertEquals(Verdict.STOPPED_BY_USER, v(exit = ExitCause.User(null), returns24h = 9))

    @Test
    fun `row 11 bounce doubles the first wait up to 30 minutes`() {
        val base = 30_000L
        assertEquals(30_000L, StoppedReturnPolicy.firstWaitMs(0, base))
        assertEquals(60_000L, StoppedReturnPolicy.firstWaitMs(1, base))
        assertEquals(120_000L, StoppedReturnPolicy.firstWaitMs(2, base))
        assertEquals(1_800_000L, StoppedReturnPolicy.firstWaitMs(20, base))
    }

    @Test
    fun `a death within 10 minutes of our last return extends the bounce streak, a later one resets it`() {
        val min = 60_000L
        assertEquals(1, StoppedReturnPolicy.bounceStreak(previousStreak = 0, sinceLastReturnMs = 9 * min))
        assertEquals(3, StoppedReturnPolicy.bounceStreak(previousStreak = 2, sinceLastReturnMs = 5 * min))
        assertEquals(0, StoppedReturnPolicy.bounceStreak(previousStreak = 2, sinceLastReturnMs = 10 * min))
        assertEquals(0, StoppedReturnPolicy.bounceStreak(previousStreak = 2, sinceLastReturnMs = null))
    }

    @Test
    fun `the rolling window counts only returns inside 24 hours`() {
        val h = 3_600_000L
        val now = 100 * h
        assertEquals(2, StoppedReturnPolicy.countInWindow(listOf(now - 1, now - 23 * h, now - 25 * h, now - 24 * h), now))
        assertEquals(0, StoppedReturnPolicy.countInWindow(emptyList(), now))
    }

    @Test
    fun `row 7 with a plain memory kill and an unreadable flag at the death leaves the app alone (GP-L5)`() {
        val plain = ExitCause.Memory(null, Feature.MEMORY)
        assertEquals(
            Verdict.STOPPED_UNKNOWN,
            StoppedReturnPolicy.verdict(Input(stoppedAtDeath = null, stoppedNow = true, exit = plain, exitReadable = true, newerExitIsUser = false, phoneReturnsLast24h = 0)),
        )
        val named = ExitCause.Memory(Maker.HONOR_HUAWEI, Feature.LOW_MEM)
        assertEquals(
            "a memory kill the phone's own tag names still returns",
            Verdict.RETURN_AFTER_OEM,
            StoppedReturnPolicy.verdict(Input(stoppedAtDeath = null, stoppedNow = true, exit = named, exitReadable = true, newerExitIsUser = false, phoneReturnsLast24h = 0)),
        )
    }
}
