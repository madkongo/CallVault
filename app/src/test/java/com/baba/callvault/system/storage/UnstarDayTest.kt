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

/**
 * O1 (BabApps #441 comment 1, G11-D): the unstar dialog says "today" or "tomorrow" from the LOCAL DATE of the scheduler's own
 * next-run instant ([UnstarGuard.Ask.nextSweepAtMillis]) against today's local date, and names the time of that same instant.
 */
class UnstarDayTest {

    private val saved = TimeZone.getDefault()

    @After
    fun restore() = TimeZone.setDefault(saved)

    private fun at(zone: String, text: String): Long {
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        return LocalDateTime.parse(text).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
    }

    private fun sweep(now: Long, hour: Int, minute: Int) = RetentionScheduler.nextRunMillis(now, hour, minute)

    @Test
    fun `a clean-up later today reads today`() {
        val now = at("Asia/Jerusalem", "2026-11-27T01:00:00")
        val next = sweep(now, 3, 30)
        assertEquals(UnstarWhen.When(next, Day.TODAY), UnstarWhen.of(next, 3, 30, now))
    }

    @Test
    fun `a clean-up time already past today reads tomorrow`() {
        val now = at("Asia/Jerusalem", "2026-11-27T10:00:00")
        val next = sweep(now, 3, 30)
        assertEquals(UnstarWhen.When(next, Day.TOMORROW), UnstarWhen.of(next, 3, 30, now))
    }

    @Test
    fun `one millisecond before midnight, a midnight clean-up reads tomorrow`() {
        val now = at("Asia/Jerusalem", "2026-11-27T23:59:59.999")
        val next = sweep(now, 0, 0)
        assertEquals(UnstarWhen.When(next, Day.TOMORROW), UnstarWhen.of(next, 0, 0, now))
    }

    @Test
    fun `at midnight, a clean-up a minute before midnight reads today`() {
        val now = at("Asia/Jerusalem", "2026-11-27T00:00:00")
        val next = sweep(now, 23, 59)
        assertEquals(UnstarWhen.When(next, Day.TODAY), UnstarWhen.of(next, 23, 59, now))
    }

    @Test
    fun `on the spring-forward night a clean-up in the skipped hour still reads today`() {
        // Europe/Berlin skips 02:00-03:00 on 2026-03-29; the lenient calendar runs a 02:30 clean-up at 03:30 the same day.
        val now = at("Europe/Berlin", "2026-03-29T01:00:00")
        val next = sweep(now, 2, 30)
        assertEquals(Day.TODAY, UnstarWhen.of(next, 2, 30, now).day)
    }

    @Test
    fun `the evening before the fall-back night, a clean-up in the repeated hour reads tomorrow`() {
        val now = at("Europe/Berlin", "2026-10-24T23:00:00")
        val next = sweep(now, 2, 30)
        assertEquals(UnstarWhen.When(next, Day.TOMORROW), UnstarWhen.of(next, 2, 30, now))
    }

    @Test
    fun `after a zone change the day is read in the new zone from the same instant`() {
        // Asked at 22:00 in Jerusalem: the 03:00 clean-up is tomorrow there. In New York the same instant is 20:00 today.
        val asked = at("Asia/Jerusalem", "2026-11-27T22:00:00")
        val next = sweep(asked, 3, 0)
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        val now = asked + 60_000L
        assertEquals(UnstarWhen.When(next, Day.TODAY), UnstarWhen.of(next, 3, 0, now))
    }

    @Test
    fun `after a zone change that puts the instant two local days away, the next run is worked out again in the new zone`() {
        // Asked at 23:45 in Berlin the evening before the fall-back night: the 23:40 clean-up is 24 h 55 min ahead.
        // In UTC+2 "now" is 23:45 on the 24th and that instant is 00:40 on the 26th, two local days later.
        val asked = at("Europe/Berlin", "2026-10-24T23:45:00")
        val next = sweep(asked, 23, 40)
        TimeZone.setDefault(TimeZone.getTimeZone("Etc/GMT-2"))
        val now = asked + 1_000L
        val zone = ZoneId.of("Etc/GMT-2")
        val gapDays = java.time.temporal.ChronoUnit.DAYS.between(
            java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate(),
            java.time.Instant.ofEpochMilli(next).atZone(zone).toLocalDate(),
        )
        assertEquals("the case must reach the two-day branch", 2L, gapDays)
        val result = UnstarWhen.of(next, 23, 40, now)
        assertEquals(RetentionScheduler.nextRunMillis(now, 23, 40), result.atMillis)
        assertEquals(Day.TOMORROW, result.day)
    }

    @Test
    fun `a dialog left open past the clean-up time names the next one, not the one that has passed`() {
        val asked = at("Asia/Jerusalem", "2026-11-27T03:00:00")
        val next = sweep(asked, 3, 30)
        val now = next + 10 * 60_000L // 03:40, same date
        val result = UnstarWhen.of(next, 3, 30, now)
        assertEquals(RetentionScheduler.nextRunMillis(now, 3, 30), result.atMillis)
        assertEquals(Day.TOMORROW, result.day)
    }
}
