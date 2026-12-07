/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.system.storage.UnstarWhen.Day
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Row 54 (BabApps #528): the dialog's day word is worked out again when the local date changes while it is open. */
class UnstarMidnightTest {

    private val saved = TimeZone.getDefault()
    private val zone = "Asia/Jerusalem"

    @After
    fun restore() = TimeZone.setDefault(saved)

    private fun at(text: String): Long {
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        return LocalDateTime.parse(text).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
    }

    @Test
    fun `a dialog opened before midnight says tomorrow, and today once the date has changed`() {
        val before = at("2026-11-27T23:50:00")
        val sweepAt = RetentionScheduler.nextRunMillis(before, 3, 30)
        assertEquals(Day.TOMORROW, UnstarWhen.of(sweepAt, 3, 30, before).day)

        val after = at("2026-11-28T00:05:00")
        assertEquals(UnstarWhen.When(sweepAt, Day.TODAY), UnstarWhen.of(sweepAt, 3, 30, after))
    }

    @Test
    fun `the wait for midnight is cut into short pieces`() {
        assertEquals(30_000L, UnstarWhen.MAX_WAIT_PIECE_MS)
    }

    @Test
    fun `the refresh is due just after the next local midnight`() {
        val now = at("2026-11-27T23:50:00")
        assertEquals(10 * 60_000L + UnstarWhen.REFRESH_SLACK_MS, UnstarWhen.millisUntilDateChange(now))
    }

    @Test
    fun `the refresh on a 25-hour autumn day follows the local calendar, not 24 hours`() {
        val now = at("2026-10-25T00:30:00") // Jerusalem ends summer time on 2026-10-25: that day has 25 hours
        assertEquals(24 * 3_600_000L + 30 * 60_000L + UnstarWhen.REFRESH_SLACK_MS, UnstarWhen.millisUntilDateChange(now))
    }
}
