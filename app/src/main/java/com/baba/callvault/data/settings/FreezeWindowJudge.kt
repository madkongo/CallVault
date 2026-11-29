/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.services.call.ContactIgnoreRule
import com.baba.callvault.services.call.NumberEvidence

/**
 * Judges the calls recorded while a skip list could not be read, by the list as it reads now (G09-A F2, design 3.5). Pure: the
 * contact lookup and the number matcher come in, nothing is read or written here. Nothing is ever decided FOR the user: the
 * result only sorts the calls into "would have been recorded", "would have been skipped" and "can't tell", and the card lists
 * the last two so the user can delete by hand.
 */
object FreezeWindowJudge {

    enum class Verdict { WOULD_RECORD, WOULD_SKIP, CANT_TELL }

    /** What the card needs of one call: its name (to find it in the list) and what the name or the call log said about it. */
    data class Call(
        val name: String,
        val startedAtMs: Long?,
        val number: String?,
        val incoming: Boolean?,
        val voipApp: String?,
        /** The installed package the app's label in the name resolves to; null when it does not (an uninstalled app). */
        val voipPackage: String? = null,
    )

    data class Judgement(val wouldRecord: Int, val wouldSkip: List<Call>, val cantTell: List<Call>) {
        val needsReview: Boolean get() = wouldSkip.isNotEmpty() || cantTell.isNotEmpty()
    }

    /** The filters as they read now; an unreadable one cannot be judged by, so the window is not judged at all (card keeps asking). */
    data class Filters(val incoming: ContactFilter, val outgoing: ContactFilter, val app: AppFilter)

    fun filtersOf(raw: Map<String, *>): Filters? {
        val inc = (ContactFilterRead.read(raw, true) as? FilterRead.Known)?.value ?: return null
        val out = (ContactFilterRead.read(raw, false) as? FilterRead.Known)?.value ?: return null
        val app = (AppFilterRead.read(raw) as? FilterRead.Known)?.value ?: return null
        return Filters(inc, out, app)
    }

    /** True when [startedAtMs] lies in the window; [untilMs] is open-ended while the filter is still unknown. */
    fun inWindow(startedAtMs: Long, sinceMs: Long, untilMs: Long?): Boolean = startedAtMs >= sinceMs && (untilMs == null || startedAtMs <= untilMs)

    fun judge(
        calls: List<Call>,
        filters: Filters,
        matcher: ContactIgnoreRule.Matcher,
        isKnownContact: (String) -> Boolean,
    ): Judgement {
        var record = 0
        val skip = ArrayList<Call>()
        val unsure = ArrayList<Call>()
        for (call in calls) {
            when (verdict(call, filters, matcher, isKnownContact)) {
                Verdict.WOULD_RECORD -> record++
                Verdict.WOULD_SKIP -> skip += call
                Verdict.CANT_TELL -> unsure += call
            }
        }
        return Judgement(record, skip, unsure)
    }

    fun verdict(call: Call, filters: Filters, matcher: ContactIgnoreRule.Matcher, isKnownContact: (String) -> Boolean): Verdict {
        if (call.voipApp != null) return appVerdict(call, filters)
        val incoming = call.incoming
        val bothOff = filters.incoming.mode == IgnoreContactsMode.NONE && filters.outgoing.mode == IgnoreContactsMode.NONE
        if (bothOff) return Verdict.WOULD_RECORD
        val filter = when (incoming) {
            true -> filters.incoming
            false -> filters.outgoing
            null -> return Verdict.CANT_TELL
        }
        if (filter.mode == IgnoreContactsMode.NONE) return Verdict.WOULD_RECORD
        val number = call.number?.takeIf { it.isNotBlank() } ?: return Verdict.CANT_TELL
        if (filter.mode == IgnoreContactsMode.ALL) {
            // A lookup that cannot answer (no permission, provider error) is "can't tell", never "would record".
            val known = runCatching { isKnownContact(number) }.getOrNull() ?: return Verdict.CANT_TELL
            return if (known) Verdict.WOULD_SKIP else Verdict.WOULD_RECORD
        }
        val decision = ContactIgnoreRule.decide(
            evidence = NumberEvidence.Known(number),
            mode = filter.mode,
            ignoredNumbers = if (filter.mode == IgnoreContactsMode.SELECTED) filter.list else emptySet(),
            isKnownContact = { false },
            recordOnlyNumbers = if (filter.mode == IgnoreContactsMode.ONLY_SELECTED) filter.list else emptySet(),
            matcher = matcher,
        )
        return if (decision.ignore) Verdict.WOULD_SKIP else Verdict.WOULD_RECORD
    }

    /**
     * An app call carries the app's label in its name; the caller resolves it to the installed package ([Call.voipPackage]) and the
     * app list is matched by that. An app that cannot be told (the label no longer resolves) cannot be judged against a list that
     * might name it. The contact filters reach an app call only through the switch, and only when one of them is active; the call
     * carries a name, not a number, so that case is never guessed.
     */
    private fun appVerdict(call: Call, filters: Filters): Verdict {
        val excluded = filters.app.excludedPackages
        if (excluded.isNotEmpty()) {
            val pkg = call.voipPackage ?: return Verdict.CANT_TELL
            if (pkg in excluded) return Verdict.WOULD_SKIP
        }
        val contactFilterActive = filters.incoming.mode != IgnoreContactsMode.NONE || filters.outgoing.mode != IgnoreContactsMode.NONE
        return if (filters.app.applyContactFilters && contactFilterActive) Verdict.CANT_TELL else Verdict.WOULD_RECORD
    }
}
