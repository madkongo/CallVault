/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.data.settings.ContactFilterRead
import com.baba.callvault.data.settings.FilterRead
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.NumberMatch
import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.utils.PhoneNumberManager.Companion.normalisePhoneNumber
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SessionLines

/**
 * The user's own rules for one call, in ONE place: direction switches, ignore anonymous, ignore cross-country, ignored contacts, and "record only
 * selected contacts". The live call path ([CallSessionManager]) and the count of calls missed before the first unlock
 * ([com.baba.callvault.services.boot.BootUnlockGap]) both ask [evaluate], so the two cannot drift: a call these rules skip is never counted as
 * "not recorded" (BabApps N2-019 r2 HIGH-1; extracted from `CallSessionManager.shouldAutoRecord` with no change to what it decides).
 *
 * Besides the answer, [AutoRecord.doubts] says when a call was let through only by the "when in doubt, record" fallback because a rule could not be
 * checked. The live path ignores it, as it always did; a caller that must CLAIM something about the call must not.
 *
 * Not thread-safe to share: build one per evaluation (it holds nothing but the context and the preferences).
 */
internal class AutoRecordRules(
    private val appContext: Context,
    private val preferences: AppPreferences,
    /**
     * The saved-contact lookup is cancelled after this long, or never when null. The LIVE call path passes nothing: its decision waits for a slow
     * provider exactly as it always did (a bound there would record a call from a contact the user chose not to record, N2-019 r4 MEDIUM-D). Only
     * the unlock count passes a bound, so a hung provider cannot hold its process-wide lock.
     */
    private val lookupTimeoutMs: Long? = null,
    /** Called (off the main thread) when a bounded lookup passed its bound without the provider acknowledging the cancel: the count says it in the always-on log. */
    private val onLookupStall: (Long) -> Unit = {},
    /** The provider query itself (a test hands in one that honours the cancellation signal like a real provider; the shadow resolver does not carry it). */
    private val queryContacts: (Uri, android.os.CancellationSignal?) -> android.database.Cursor? = { uri, signal ->
        appContext.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null, signal)
    },
) {

    /** Determines whether a call should be automatically recorded based on user preferences. */
    fun evaluate(metadata: RecordingMetadata, evidence: NumberEvidence): AutoRecord {
        val rawNumber = metadata.rawPhoneNumber?.trim().orEmpty()
        val normalisedNumber = normalisePhoneNumber(rawNumber)
        // #265: only a number the phone said is withheld is anonymous; an unread one is not (it records).
        val isAnonymous = normalisedNumber.isBlank() && evidence !is NumberEvidence.Unknown
        val unknown = evidence as? NumberEvidence.Unknown
        val notes = mutableListOf<SafeLine>()
        val doubts = linkedSetOf<RuleDoubt>()
        val matcher = numberMatcher()

        when (metadata.direction) {
            RecordingDirection.INCOMING -> {
                if (!preferences.isAutoRecordIncomingEnabled()) {
                    AppLogger.i(TAG, "Auto-record for incoming call is disabled")
                    return AutoRecord(record = false)
                }
                notes += missingRuleInputs(doubts)
                if (unknown != null && numberRuleSetFor(RecordingDirection.INCOMING)) doubts += RuleDoubt.NUMBER_UNREAD

                if (isAnonymous) {
                    if (preferences.isIgnoreAnonymousIncomingEnabled()) {
                        AppLogger.i(TAG, "Auto-record is ignoring incoming call since it's anonymous.")
                        return AutoRecord(record = false, ruleSkip = AutoRecord.RULE_ANONYMOUS)
                    }
                }
                if (unknown != null && preferences.isIgnoreAnonymousIncomingEnabled()) notes += notApplied(AutoRecord.RULE_ANONYMOUS, unknown)
                if (unknown != null && preferences.isIgnoreCrossCountryIncomingEnabled()) notes += notApplied(AutoRecord.RULE_CROSS_COUNTRY, unknown)

                // An unread number is marked cross-country by the enrichment ("assume the worst"); that is no reading.
                if (unknown == null && metadata.isCrossCountry && preferences.isIgnoreCrossCountryIncomingEnabled()) {
                    AppLogger.i(TAG, "Auto-record is ignoring incoming call since it's cross-country.")
                    return AutoRecord(record = false, ruleSkip = AutoRecord.RULE_CROSS_COUNTRY)
                }

                val contacts = ignoreContact(evidence, RecordingDirection.INCOMING, matcher)
                if (contacts.decision.ignore) {
                    AppLogger.i(TAG, "Auto-record is ignoring incoming call based on contact filtering.")
                    return AutoRecord(record = false, ruleSkip = contactRule(preferences.getIgnoreContactsModeIncoming()), lines = notes + contacts.decision.lines)
                }

                AppLogger.i(TAG, "Auto-record is enabled for this incoming call.")
                doubts += contacts.doubts
                return AutoRecord(record = true, lines = notes + contacts.decision.lines, doubts = doubts.toList())
            }
            RecordingDirection.OUTGOING -> {
                if (!preferences.isAutoRecordOutgoingEnabled()) {
                    AppLogger.i(TAG, "Auto-record for outgoing call is disabled")
                    return AutoRecord(record = false)
                }
                notes += missingRuleInputs(doubts)
                if (unknown != null && numberRuleSetFor(RecordingDirection.OUTGOING)) doubts += RuleDoubt.NUMBER_UNREAD

                if (unknown != null && preferences.isIgnoreCrossCountryOutgoingEnabled()) notes += notApplied(AutoRecord.RULE_CROSS_COUNTRY, unknown)
                if (unknown == null && metadata.isCrossCountry && preferences.isIgnoreCrossCountryOutgoingEnabled()) {
                    AppLogger.i(TAG, "Auto-record is ignoring outgoing call since it's cross-country.")
                    return AutoRecord(record = false, ruleSkip = AutoRecord.RULE_CROSS_COUNTRY)
                }

                val contacts = ignoreContact(evidence, RecordingDirection.OUTGOING, matcher)
                if (contacts.decision.ignore) {
                    AppLogger.i(TAG, "Auto-record is ignoring outgoing call for based on contact filtering.")
                    return AutoRecord(record = false, ruleSkip = contactRule(preferences.getIgnoreContactsModeOutgoing()), lines = notes + contacts.decision.lines)
                }

                AppLogger.i(TAG, "Auto-record is enabled for this outgoing call.")
                doubts += contacts.doubts
                return AutoRecord(record = true, lines = notes + contacts.decision.lines, doubts = doubts.toList())
            }
        }
    }

    /**
     * Whether a rule that goes by the caller's number is set for [direction]: only then does an unread number leave the answer in doubt. The contact
     * filter is read through [ContactFilterRead] (as the decision itself does), so an unknown stored mode is warned about once, not twice; a filter
     * that cannot be read is already a doubt of its own.
     */
    private fun numberRuleSetFor(direction: RecordingDirection): Boolean {
        val incoming = direction == RecordingDirection.INCOMING
        val mode = (ContactFilterRead.read(preferences.rawValues(), incoming) as? FilterRead.Known)?.value?.mode
        val byContacts = mode != null && mode != AppPreferences.IgnoreContactsMode.NONE
        return byContacts || if (incoming) {
            preferences.isIgnoreAnonymousIncomingEnabled() || preferences.isIgnoreCrossCountryIncomingEnabled()
        } else {
            preferences.isIgnoreCrossCountryOutgoingEnabled()
        }
    }

    /**
     * N2-051: a configured rule whose permission is missing records the call (contacts: no lookup; call log: every
     * number unknown); this names it, once per call, through the acting evaluation's lines. Such a rule, or a check that
     * itself failed, leaves the call in doubt ([RuleDoubt.RULE_INPUT_MISSING]).
     */
    private fun missingRuleInputs(doubts: MutableSet<RuleDoubt>): List<SafeLine> =
        runCatching { RuleInputs.missing(appContext).map { SafeLine.of(it.word) } }
            .onSuccess { if (it.isNotEmpty()) doubts += RuleDoubt.RULE_INPUT_MISSING }
            .getOrElse { doubts += RuleDoubt.RULE_INPUT_MISSING; listOf(SafeLine.of(SessionLines.RULE_INPUTS_UNREADABLE, Arg.cls(it))) }

    private fun notApplied(rule: String, unknown: NumberEvidence.Unknown): SafeLine =
        SafeLine.of(SessionLines.RULE_NOT_APPLIED_NUMBER, CarrierDecision.Rule.wordArg(rule), Arg.line(unknown.line))

    /** The contact decision of one call, and what could not be checked while making it. */
    private class ContactJudged(val decision: ContactIgnoreRule.Decision, val doubts: Set<RuleDoubt>)

    /**
     * The contact filter of [direction], read as ONE unit (G09-A F1). A filter that cannot be read (a wrong-typed mode, or a
     * selected list that is not a list) RECORDS the call and says so; it never skips from a list that read as empty. The
     * distribution freeze (DistributionFreeze) is read by the distributors, not here: nothing new is written on this path.
     */
    private fun ignoreContact(evidence: NumberEvidence, direction: RecordingDirection, matcher: RegionMatcher): ContactJudged =
        when (val filter = ContactFilterRead.read(preferences.rawValues(), direction == RecordingDirection.INCOMING)) {
            FilterRead.Unknown -> ContactJudged(
                ContactIgnoreRule.Decision(false, listOf(SafeLine.of(SessionLines.RULE_CONTACT_FILTER_UNREADABLE, Arg.code(direction)))),
                setOf(RuleDoubt.FILTER_UNREADABLE),
            )
            is FilterRead.Known -> ignoreContact(
                evidence, filter.value.mode,
                if (filter.value.mode == AppPreferences.IgnoreContactsMode.SELECTED) filter.value.list else emptySet(),
                if (filter.value.mode == AppPreferences.IgnoreContactsMode.ONLY_SELECTED) filter.value.list else emptySet(),
                matcher,
            )
        }

    private fun ignoreContact(
        evidence: NumberEvidence,
        mode: AppPreferences.IgnoreContactsMode,
        ignoredNumbers: Set<String>,
        recordOnlyNumbers: Set<String>,
        matcher: RegionMatcher,
    ): ContactJudged {
        val normalisedNumber = (evidence as? NumberEvidence.Known)?.number?.let(::normalisePhoneNumber).orEmpty()
        var lookupFailed = false
        var lookupTimedOut = false
        val decision = ContactIgnoreRule.decide(
            evidence = evidence,
            mode = mode,
            ignoredNumbers = ignoredNumbers,
            isKnownContact = {
                try {
                    isSavedContact(normalisedNumber)
                } catch (e: BoundedQuery.TimedOut) {
                    lookupTimedOut = true
                    AppLogger.w(TAG, "Contact lookup timed out after ${e.afterMs} ms (${e.cause?.javaClass?.simpleName}); recording the call")
                    throw e
                } catch (e: Exception) {
                    lookupFailed = true
                    throw e
                }
            },
            recordOnlyNumbers = recordOnlyNumbers,
            matcher = matcher.matcher,
        )
        val doubts = buildSet {
            if (lookupFailed) add(RuleDoubt.LOOKUP_FAILED)
            if (lookupTimedOut) add(RuleDoubt.LOOKUP_TIMED_OUT)
            if (decision.lines.any { it.template == SessionLines.RULE_RECORD_ONLY_UNSURE || it.template == SessionLines.RULE_IGNORE_SELECTED_UNSURE }) add(RuleDoubt.MATCH_UNSURE)
        }
        // The region and where it came from go with every line about a match (R3-5): never a number.
        val wrapped = decision.copy(lines = decision.lines.map { SafeLine.of(SessionLines.LINE_WITH_REGION, Arg.line(it), Arg.region(matcher.region.label)) })
        return ContactJudged(wrapped, doubts)
    }

    private fun contactRule(mode: AppPreferences.IgnoreContactsMode): String =
        if (mode == AppPreferences.IgnoreContactsMode.ONLY_SELECTED) AutoRecord.RULE_RECORD_ONLY else AutoRecord.RULE_CONTACTS

    /** The matcher and the region it reads national numbers in, for one call's rules. */
    private class RegionMatcher(val region: HomeRegion, val matcher: ContactIgnoreRule.Matcher)

    /**
     * The number matcher for one evaluation (#192): the asset-loaded library and the home region read now, never cached
     * across calls (a SIM can be swapped). A manager that cannot be built leaves the library null, so every answer is
     * UNSURE (record) with its line, never the old 9-digit tail.
     */
    private fun numberMatcher(): RegionMatcher {
        val manager = runCatching { PhoneNumberManager.getInstance(appContext) }.getOrNull()
        val util = manager?.let { runCatching { it.phoneUtil }.getOrNull() }
        val region = manager?.let { runCatching { it.homeRegion() }.getOrNull() } ?: HomeRegion(null, HomeRegion.Source.NONE)
        return RegionMatcher(region) { listed, caller -> NumberMatch.match(util, listed, caller, region) }
    }

    /**
     * Whether [normalisedNumber] belongs to a saved contact.
     *
     * Only reached in [AppPreferences.IgnoreContactsMode.ALL], and only for a non-blank number —
     * [ContactIgnoreRule] guarantees both. It is allowed to throw; the rule catches it and records the
     * call, because failing to record is the worse of the two mistakes.
     */
    private fun isSavedContact(normalisedNumber: String): Boolean {
        if (!PermissionChecks.hasContactsPermission(appContext)) return false

        val lookupUri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(normalisedNumber)
        )
        // A contact was found if the cursor has a first row; a null cursor means the provider gave us nothing, which is not a match either.
        fun found(signal: android.os.CancellationSignal?): Boolean = queryContacts(lookupUri, signal)?.use { it.moveToFirst() } ?: false
        // Bounded only for the unlock count (N2-019 r3): a provider that hangs is cancelled, the rule records the call, and the timeout is said.
        val bound = lookupTimeoutMs ?: return found(null)
        return BoundedQuery.within(bound, onNoAck = { BoundedQuery.logNoAck(it); onLookupStall(it) }) { signal -> found(signal) }
    }

    private companion object {
        const val TAG = "CV:CallSessionManager"
    }
}
