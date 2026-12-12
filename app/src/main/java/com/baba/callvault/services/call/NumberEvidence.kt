/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SessionLines

/**
 * What a call-state event says about the other party's number (#265; G03 design note §3.2).
 *
 * The old code had one state for all three: a blank number. So a call whose number had simply not arrived yet (the
 * post-boot listener forwards none, a phone without the call-log permission never gets one) was judged as withheld,
 * and "record only selected" or "ignore withheld numbers" skipped it. Rules on [Unknown] now record.
 */
sealed class NumberEvidence {
    /** The number, as the phone reported it (or the dialled number of an outgoing call). */
    data class Known(val number: String) : NumberEvidence()

    /** The phone said the caller hid the number: an empty extra, or one of the anonymous tokens. */
    data object Withheld : NumberEvidence()

    /** No reading at all. Never treated as [Withheld]. */
    data class Unknown(val why: Why) : NumberEvidence()

    enum class Why { NOT_YET, NO_PERMISSION, NOT_PROVEN }

    /** For always-on lines: a kind, never the number. */
    val line: SafeLine
        get() = SafeLine.of(
            when (this) {
                is Known -> SessionLines.NUM_KNOWN
                Withheld -> SessionLines.NUM_WITHHELD
                is Unknown -> when (why) {
                    Why.NOT_YET -> SessionLines.NUM_UNKNOWN_NOT_YET
                    Why.NO_PERMISSION -> SessionLines.NUM_UNKNOWN_NO_PERMISSION
                    Why.NOT_PROVEN -> SessionLines.NUM_UNKNOWN_NOT_PROVEN
                }
            },
        )

    /** How much this says; a later event never replaces evidence with less of it. */
    internal val rank: Int get() = when (this) {
        is Unknown -> 0
        Withheld -> 1
        is Known -> 2
    }

    companion object {
        /**
         * @param extra the event's number extra as delivered (null = no extra at all).
         * @param resolved the number after the OEM tokens are removed and a dialled number is preferred, or null.
         * @param hasCallLogPermission without READ_CALL_LOG Android never sends the number.
         */
        fun of(extra: String?, resolved: String?, hasCallLogPermission: Boolean): NumberEvidence = when {
            !resolved.isNullOrBlank() -> Known(resolved)
            extra != null && PhoneNumberManager.sanitizeOemNumber(extra) == null -> Withheld
            !hasCallLogPermission -> Unknown(Why.NO_PERMISSION)
            else -> Unknown(Why.NOT_YET)
        }

        /** The more informative of [old] and [new] (same rank: the newer). */
        fun best(old: NumberEvidence?, new: NumberEvidence): NumberEvidence =
            if (old != null && old.rank > new.rank) old else new
    }
}
