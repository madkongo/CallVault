/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Later" on the waiting-calls screen asks when to ask again (owner, OP12 2026-12-09). */
class WaitlistSnoozeTest {

    private val zone = ZoneId.of("Asia/Jerusalem")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `next time I open CallVault sets no snooze`() {
        assertEquals(0L, WaitlistSnooze.NEXT_OPEN.untilMs(at(2026, 12, 9, 14), zone))
    }

    @Test
    fun `in one hour is an hour from now`() {
        val now = at(2026, 12, 9, 14, 20)
        assertEquals(now + 3_600_000L, WaitlistSnooze.ONE_HOUR.untilMs(now, zone))
    }

    @Test
    fun `tomorrow is the next day at nine local time`() {
        assertEquals(at(2026, 12, 10, 9), WaitlistSnooze.TOMORROW.untilMs(at(2026, 12, 9, 14, 20), zone))
        assertEquals("late evening", at(2026, 12, 10, 9), WaitlistSnooze.TOMORROW.untilMs(at(2026, 12, 9, 23, 59), zone))
        assertEquals("just after midnight is still the next calendar day", at(2026, 12, 11, 9), WaitlistSnooze.TOMORROW.untilMs(at(2026, 12, 10, 0, 30), zone))
    }

    @Test
    fun `tomorrow across a clock change is still nine local time`() {
        // Israel moves to summer time on Friday 2027-03-26 at 02:00.
        assertEquals(at(2027, 3, 26, 9), WaitlistSnooze.TOMORROW.untilMs(at(2027, 3, 25, 22), zone))
    }

    @Test
    fun `a snooze holds until its time and not after`() {
        val until = at(2026, 12, 9, 15)
        assertTrue(WaitlistSnooze.isSnoozed(until, until - 1))
        assertFalse("its time has come", WaitlistSnooze.isSnoozed(until, until))
        assertFalse(WaitlistSnooze.isSnoozed(until, until + 60_000))
        assertFalse("no snooze stored", WaitlistSnooze.isSnoozed(0L, until))
    }

    @Test
    fun `a snooze further away than any choice can set is ignored, so a clock set back cannot hide the screen for days`() {
        val now = at(2026, 12, 9, 15)
        assertTrue("the longest real choice, 00:01 to the next day 09:00", WaitlistSnooze.isSnoozed(WaitlistSnooze.TOMORROW.untilMs(at(2026, 12, 9, 0, 1), zone), at(2026, 12, 9, 0, 1)))
        assertFalse(WaitlistSnooze.isSnoozed(now + 3 * 24 * 3_600_000L, now))
    }
}
