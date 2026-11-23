/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.calls.CallKind
import com.baba.callvault.data.calls.PhoneCall
import com.baba.callvault.data.calls.PhoneCallMatch

/**
 * Whether the phone's call log holds a carrier row for a recording started for a call named self-managed (audit #9).
 * A real carrier call has one; Meet or Slack does not. Only a log that was read and holds no matching row is
 * [Row.ABSENT]; an unreadable log (no permission, a failed read) or an unknown start is [Row.UNKNOWN], which keeps.
 */
object SelfManagedCallLogCheck {
    enum class Row { PRESENT, ABSENT, UNKNOWN }

    /** How far before a row's logged start the recording may begin (off-hook against the logged date). */
    const val EARLY_SLACK_MS = PhoneCallMatch.JUST_ENDED_START_SLOP_MS

    /** How long after a row's logged end the recording may begin: DURATION counts from the answer, so ring time is added. */
    const val LATE_SLACK_MS = PhoneCallMatch.JUST_ENDED_EARLY_RING_MS

    /** How far back the log is read; an empty log over this span is read as unreadable, never as "no carrier row". */
    const val LOOKBACK_MS = 30L * 24 * 60 * 60 * 1000

    /**
     * [rows] is the call log over the last [LOOKBACK_MS], newest first. A row is this call's when its span covers the
     * recording's start (row start - [EARLY_SLACK_MS] <= start <= row start + duration + [LATE_SLACK_MS]); an answered
     * row only. A log with no rows at all is [Row.UNKNOWN]: a phone whose log is empty or blocked proves nothing.
     */
    fun rowFor(rows: List<PhoneCall>?, startedAtMs: Long?): Row = when {
        rows == null || rows.isEmpty() || startedAtMs == null -> Row.UNKNOWN
        rows.any { covers(it, startedAtMs) } -> Row.PRESENT
        else -> Row.ABSENT
    }

    private fun covers(call: PhoneCall, startedAtMs: Long): Boolean =
        (call.kind == CallKind.INCOMING || call.kind == CallKind.OUTGOING) &&
            startedAtMs >= call.startedAt - EARLY_SLACK_MS &&
            startedAtMs <= call.startedAt + call.durationSeconds * 1000L + LATE_SLACK_MS
}
