/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Which day the unstar dialog names for the next clean-up (O1, BabApps #441 comment 1): "today" or "tomorrow", from the LOCAL
 * DATE of the scheduler's own next-run instant ([UnstarGuard.Ask.nextSweepAtMillis]) against today's local date. Pure; the
 * zone is the device's current one, read per call, so a zone change since the ask is taken into account.
 *
 * The instant is used as it is while it is still ahead and falls on today or tomorrow. Otherwise (the dialog stayed open past
 * the clean-up, or a zone change put the instant two local days away) the next run is worked out again from the same
 * [RetentionScheduler.nextRunMillis] rule, which by construction lands on today or tomorrow. The caller formats the time from
 * [When.atMillis], so the day and the time always describe the same instant.
 */
object UnstarWhen {

    enum class Day { TODAY, TOMORROW }

    data class When(val atMillis: Long, val day: Day)

    fun of(nextSweepAtMillis: Long, hour: Int, minute: Int, now: Long): When {
        val zone = ZoneId.systemDefault()
        if (nextSweepAtMillis > now) {
            when (localDaysBetween(now, nextSweepAtMillis, zone)) {
                0L -> return When(nextSweepAtMillis, Day.TODAY)
                1L -> return When(nextSweepAtMillis, Day.TOMORROW)
            }
        }
        val fresh = RetentionScheduler.nextRunMillis(now, hour, minute)
        val day = if (localDaysBetween(now, fresh, zone) <= 0L) Day.TODAY else Day.TOMORROW
        return When(fresh, day)
    }

    /** The dialog's wait for midnight is cut into pieces of at most this long, each checked against the clock that counts deep sleep. */
    const val MAX_WAIT_PIECE_MS = 30_000L

    /** The dialog re-reads the clock this long after midnight, so it never lands a moment before the date has changed. */
    const val REFRESH_SLACK_MS = 1_000L

    /** Row 54 (BabApps #528): how long until the local date next changes (the zone read now), plus [REFRESH_SLACK_MS]. */
    fun millisUntilDateChange(now: Long): Long {
        val zone = ZoneId.systemDefault()
        val nextMidnight = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return (nextMidnight - now).coerceAtLeast(0L) + REFRESH_SLACK_MS
    }

    private fun localDaysBetween(from: Long, to: Long, zone: ZoneId): Long = ChronoUnit.DAYS.between(
        Instant.ofEpochMilli(from).atZone(zone).toLocalDate(),
        Instant.ofEpochMilli(to).atZone(zone).toLocalDate(),
    )
}
