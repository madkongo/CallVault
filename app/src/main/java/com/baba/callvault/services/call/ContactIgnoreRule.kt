/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SessionLines
import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.NumberMatch
import com.baba.callvault.utils.PhoneNumberManager.Companion.normalisePhoneNumber

/**
 * Whether a call is skipped because of who it is with.
 *
 * **The two failure directions are not equal.** Wrongly ignoring means the call is silently never
 * recorded, and the user finds out when they go looking for it. Wrongly recording costs a file they can
 * delete. So every uncertain case here resolves to *record it* — a blank number, a contacts lookup that
 * throws, a permission that is not held, and a number match that is [NumberMatch.Result.UNSURE] (#192).
 *
 * Its own file, and the lookup passed in rather than reached for, because this used to live inside
 * `CallSessionManager` where it could not be tested and where the interesting case — a provider that
 * objects — could not be exercised at all.
 */
object ContactIgnoreRule {

    private const val TAG = "CV:IgnoreRule"

    /** Compares a listed number with the caller (production: [NumberMatch] with the phone's home region). */
    fun interface Matcher {
        fun match(listed: String, caller: String): NumberMatch.Answer
    }

    /**
     * @param ignore skip auto-recording this call.
     * @param lines always-on lines that explain a doubt (no numbers or names in them), for the caller to write once.
     */
    data class Decision(val ignore: Boolean, val lines: List<SafeLine> = emptyList())

    /**
     * @param evidence what the call said about the number (#265). Only [NumberEvidence.Known] is matched; a withheld
     *   number keeps the owner's rule for "record only selected" (not auto-recorded), and an unread one records.
     * @param isKnownContact resolves whether the number belongs to a saved contact. Called at
     *   most once, only in [IgnoreContactsMode.ALL], and allowed to throw.
     */
    fun decide(
        evidence: NumberEvidence,
        mode: IgnoreContactsMode,
        ignoredNumbers: Set<String>,
        isKnownContact: () -> Boolean,
        recordOnlyNumbers: Set<String> = emptySet(),
        matcher: Matcher,
    ): Decision {
        // "Record only these people": here skipping is the normal answer, so a call with nothing to
        // match on — withheld, Teams, a short code — is not recorded automatically. The user can still
        // press Record on the call's notification.
        val normalisedNumber = (evidence as? NumberEvidence.Known)?.number?.let(::normalisePhoneNumber).orEmpty()
        if (mode == IgnoreContactsMode.ONLY_SELECTED) {
            // An unread number is not a withheld one: the call may well be someone on the list (#265).
            if (evidence is NumberEvidence.Unknown) {
                return Decision(ignore = false, lines = listOf(SafeLine.of(SessionLines.RULE_RECORD_ONLY_NOT_APPLIED, Arg.line(evidence.line))))
            }
            if (normalisedNumber.isBlank()) return Decision(ignore = true)
            return recordOnly(normalisedNumber, recordOnlyNumbers, matcher)
        }
        // Nothing to match on. Previously this built a `PhoneLookup` URI out of an empty string and
        // asked the contacts provider about it, which can throw straight up through the call-state
        // handler — and in SELECTED mode a stray empty entry in the list would have matched, quietly
        // turning "ignore these contacts" into "ignore every unidentified call".
        if (normalisedNumber.isBlank()) return Decision(ignore = false)
        return when (mode) {
            IgnoreContactsMode.NONE, IgnoreContactsMode.ONLY_SELECTED -> Decision(ignore = false)
            IgnoreContactsMode.ALL -> Decision(
                ignore = runCatching { isKnownContact() }
                    .onFailure { AppLogger.w(TAG, "Contact lookup failed; recording the call: ${it.javaClass.simpleName}") }
                    .getOrDefault(false),
            )
            // Deliberately does not consult contacts: a list of numbers is a list of numbers, and
            // reaching for the provider here would add both a permission dependency and a second way
            // to throw.
            IgnoreContactsMode.SELECTED -> ignoreSelected(normalisedNumber, ignoredNumbers, matcher)
        }
    }

    /** Ignored only on SAME; an UNSURE entry records the call, with a line. */
    private fun ignoreSelected(caller: String, listed: Set<String>, matcher: Matcher): Decision {
        val answers = listed.map { matcher.match(it, caller) }
        if (answers.any { it.result == NumberMatch.Result.SAME }) return Decision(ignore = true)
        val unsure = answers.any { it.result == NumberMatch.Result.UNSURE }
        return Decision(ignore = false, lines = notes(answers) + listOfNotNull(if (unsure) SafeLine.of(SessionLines.RULE_IGNORE_SELECTED_UNSURE) else null))
    }

    /** Skipped only when every entry is DIFFERENT; any UNSURE records (M2: a local number saved without its area code). */
    private fun recordOnly(caller: String, listed: Set<String>, matcher: Matcher): Decision {
        val answers = listed.map { matcher.match(it, caller) }
        if (answers.any { it.result == NumberMatch.Result.SAME }) return Decision(ignore = false)
        if (answers.any { it.result == NumberMatch.Result.UNSURE }) {
            return Decision(ignore = false, lines = notes(answers) + SafeLine.of(SessionLines.RULE_RECORD_ONLY_UNSURE))
        }
        return Decision(ignore = true)
    }

    private fun notes(answers: List<NumberMatch.Answer>): List<SafeLine> = answers.mapNotNull { it.note }.distinctBy { it.render() }
}
