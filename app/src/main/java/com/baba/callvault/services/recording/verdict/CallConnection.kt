/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.calls.CallKind
import com.baba.callvault.data.calls.PhoneCall

/**
 * Whether a call connected, read from the call itself and never from a setting that may have changed since (BabApps #432,
 * N2-049, N2-100). Ringback and dial time are therefore never judged, and every outgoing call is judged, not only the ones
 * recorded from the answer.
 */
object CallConnection {

    /** A call-log row is this call's when its start is this near the start of the capture. */
    const val MATCH_WINDOW_MS = 10_000L

    /** Added at the front of the judged span: the call log's duration counts from the answer, the audio's first word comes a moment later. */
    const val ANSWER_SLACK_MS = 2_000L

    private const val NUMBER_TAIL_DIGITS = 9

    /**
     * What is known when the capture starts, or null when only the call log can say. An incoming call is recorded from the
     * answer; an outgoing one started by the answer wait on an ACTIVE read is too. An unknown direction is unknown.
     */
    fun fromStart(isOutgoing: Boolean?, startedAtAnswer: Boolean): Connection? = when {
        isOutgoing == null -> Connection.Unknown
        !isOutgoing -> Connection.Yes(0L)
        startedAtAnswer -> Connection.Yes(0L)
        else -> null
    }

    /**
     * The call-log row of the outgoing call that began recording at [startedAtWallMs] (epoch ms): a duration of 0 is a call that
     * never connected, a duration puts the answer at (captured length - duration), judged from 2 s after that. A log that cannot
     * be read, holds no row for this call, or a start that is not known is unknown, never "not connected".
     */
    fun fromCallLog(rows: List<PhoneCall>?, startedAtWallMs: Long, capturedMs: Long, number: String?): Connection {
        if (rows == null || startedAtWallMs <= 0L) return Connection.Unknown
        val row = rows
            .filter { it.kind == CallKind.OUTGOING && kotlin.math.abs(it.startedAt - startedAtWallMs) <= MATCH_WINDOW_MS && sameNumber(it.number, number) }
            .minByOrNull { kotlin.math.abs(it.startedAt - startedAtWallMs) }
            ?: return Connection.Unknown
        if (row.durationSeconds <= 0L) return Connection.No
        val offset = (capturedMs - row.durationSeconds * 1_000L).coerceAtLeast(0L) + ANSWER_SLACK_MS
        return Connection.Yes(offset.coerceAtMost(capturedMs.coerceAtLeast(0L)))
    }

    /** Equal when either number is missing (nothing to compare) or the last nine digits agree. */
    private fun sameNumber(a: String?, b: String?): Boolean {
        val x = a?.filter { it.isDigit() }.orEmpty()
        val y = b?.filter { it.isDigit() }.orEmpty()
        if (x.isEmpty() || y.isEmpty()) return true
        return x.takeLast(NUMBER_TAIL_DIGITS) == y.takeLast(NUMBER_TAIL_DIGITS)
    }
}
