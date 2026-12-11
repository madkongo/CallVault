/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.utils.safelog.SafeLine

/**
 * The phone-call rules' answer for one call (G03 design note §3.1, §3.4).
 *
 * @param record auto-record this call.
 * @param ruleSkip the rule that kept a call from auto-recording while its direction's auto-record is on (null when
 *   it records, or when auto-record is simply off for that direction).
 * @param lines always-on lines explaining a doubt or a rule that could not apply; no numbers or names.
 * @param doubts the rules that could not be checked for a call that records anyway; empty for every skip and for a clean record.
 */
internal data class AutoRecord(
    val record: Boolean,
    val ruleSkip: String? = null,
    val lines: List<SafeLine> = emptyList(),
    /** Set only when [record] is true by the "when in doubt, record" fallback: what could not be checked (see [RuleDoubt]). */
    val doubts: List<RuleDoubt> = emptyList(),
) {
    companion object {
        const val RULE_ANONYMOUS = "ignore-anonymous"
        const val RULE_CROSS_COUNTRY = "ignore-cross-country"
        const val RULE_CONTACTS = "ignore-contacts"
        const val RULE_RECORD_ONLY = "record-only-selected"
    }
}

/**
 * Why a call that the rules let through ("when in doubt, record") is still in doubt: a rule could not be checked for it. The live call path
 * records such a call as it always did; a caller that must CLAIM something about the call (the count of calls missed before the first unlock)
 * must not read the doubt as "no rule skips it".
 */
enum class RuleDoubt {
    /** A rule is set whose permission is missing (contacts), or the check of the missing inputs itself failed. */
    RULE_INPUT_MISSING,
    /** The call's number was not read, and a rule that goes by the number is set for this direction. */
    NUMBER_UNREAD,
    /** The contact filter of this direction holds a value that cannot be read. */
    FILTER_UNREADABLE,
    /** The contacts provider threw. */
    LOOKUP_FAILED,
    /** The contacts provider did not answer within its bound and the lookup was cancelled. */
    LOOKUP_TIMED_OUT,
    /** The number match answered "unsure" (a local number saved without its area code). */
    MATCH_UNSURE,
    /** The call is so close to the minimum length that the recording's own length decides. */
    LENGTH_NEAR_LIMIT,
    /** Judging the call threw. */
    JUDGE_FAILED,
    /** The count's overall judging budget was used up before this call was judged (it is retried). */
    JUDGE_OUT_OF_TIME,
}
