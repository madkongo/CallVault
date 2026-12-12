/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * What "Later" on the waiting-calls screen chose: when the screen may come up on open again (owner, OP12 2026-12-09). The time is
 * stored in [com.baba.callvault.data.AfterCallPrefs]; MainActivity's on-open look skips while it holds ([isSnoozed]), and the first
 * entry after it shows the screen. The close button and Back store nothing (today's "next time" behaviour).
 *
 * The snooze covers only the on-open screen. A call that ends during it still gets its own after-call question as usual, and
 * does not end the snooze: it simply joins the list shown when the snooze is over.
 */
internal enum class WaitlistSnooze {
    /** Today's behaviour: ask at the next entry into the app. Clears an earlier snooze. */
    NEXT_OPEN,
    ONE_HOUR,
    /** The next calendar day at [TOMORROW_HOUR]:00 local time. */
    TOMORROW;

    /** The wall-clock time (ms) before which the screen stays away; 0 for [NEXT_OPEN]. */
    fun untilMs(nowMs: Long, zone: ZoneId): Long = when (this) {
        NEXT_OPEN -> 0L
        ONE_HOUR -> nowMs + HOUR_MS
        TOMORROW -> {
            val nextMorning = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().plusDays(1)
                .atTime(LocalTime.of(TOMORROW_HOUR, 0)).atZone(zone).toInstant().toEpochMilli()
            // "Or 1 h from now if that is sooner": next morning is always at least 8 h away, so this is only a floor against odd
            // zone data; the screen never comes back sooner than the one-hour choice would bring it.
            maxOf(nextMorning, nowMs + HOUR_MS)
        }
    }

    companion object {
        const val HOUR_MS = 3_600_000L
        const val TOMORROW_HOUR = 9

        /**
         * Longer than any choice can set (00:00 to the next day 09:00 is 33 h, 34 h across a clock change). A stored time further
         * away than this means the clock was set back since: it is ignored, so a snooze can never hide the screen for days.
         */
        const val MAX_SNOOZE_MS = 36 * HOUR_MS

        fun isSnoozed(untilMs: Long, nowMs: Long): Boolean = untilMs > nowMs && untilMs - nowMs <= MAX_SNOOZE_MS
    }
}
