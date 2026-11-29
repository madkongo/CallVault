/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines

/**
 * A phone call's one decision line (G12-A1, design §2.2, N2-087, BabApps #442): what CallSessionManager decided for the call,
 * and the settings that applied at that moment, so "why was my call not recorded?" is answered with debug logging off (CH11).
 *
 * Pure, and typed so the line can hold no person: every value it renders is an enum, a number, a Boolean or a literal. The
 * rule is mapped to a literal ([Rule]); the contact lists are counts; the call's time is epoch ms under a key ending in `At`,
 * which the redactor keeps (design §0).
 */
object CarrierDecision {

    enum class Code(val wordLine: DecisionLines, val causeLine: DecisionLines) {
        MASTER_OFF(DecisionLines.PHONE_WORD_NOT_STARTED, DecisionLines.PHONE_CAUSE_MASTER_OFF),
        CALLS_OFF(DecisionLines.PHONE_WORD_NOT_STARTED, DecisionLines.PHONE_CAUSE_CALLS_OFF),
        RECORD(DecisionLines.PHONE_WORD_RECORD, DecisionLines.PHONE_CAUSE_RECORD),
        RECORD_AT_ANSWER(DecisionLines.PHONE_WORD_RECORD_AT_ANSWER, DecisionLines.PHONE_CAUSE_RECORD_AT_ANSWER),
        OFFER(DecisionLines.PHONE_WORD_OFFER, DecisionLines.PHONE_CAUSE_OFFER),
        OFFER_QUIET(DecisionLines.PHONE_WORD_OFFER_QUIET, DecisionLines.PHONE_CAUSE_OFFER_QUIET),
    }

    /** The rule that skipped a call ([AutoRecord.ruleSkip]), as a literal. */
    enum class Rule(val text: String, val wordLine: DecisionLines) {
        ANONYMOUS(AutoRecord.RULE_ANONYMOUS, DecisionLines.PHONE_RULE_ANONYMOUS),
        CROSS_COUNTRY(AutoRecord.RULE_CROSS_COUNTRY, DecisionLines.PHONE_RULE_CROSS_COUNTRY),
        CONTACTS(AutoRecord.RULE_CONTACTS, DecisionLines.PHONE_RULE_CONTACTS),
        RECORD_ONLY(AutoRecord.RULE_RECORD_ONLY, DecisionLines.PHONE_RULE_RECORD_ONLY),
        OTHER("another rule", DecisionLines.PHONE_RULE_OTHER),
        ;

        companion object {
            fun of(ruleSkip: String?): Rule? = ruleSkip?.let { skip -> entries.firstOrNull { it.text == skip } ?: OTHER }

            /** The rule as a word of ours for an always-on line, or `?` when there is none; never the raw text. */
            fun wordArg(ruleSkip: String?): Arg =
                Arg.line(SafeLine.of(of(ruleSkip)?.wordLine ?: DecisionLines.PHONE_UNREAD))
        }
    }

    /** The settings a decision read. Null is a value that could not be read (`?` in the line); never guessed. */
    data class Settings(
        val master: Boolean?,
        val calls: Boolean?,
        val autoIn: Boolean?,
        val autoOut: Boolean?,
        val fromAnswer: Boolean?,
        val minLenSeconds: Int?,
        val anonIn: Boolean?,
        val crossCountryIn: Boolean?,
        val crossCountryOut: Boolean?,
        val contactsIn: AppPreferences.IgnoreContactsMode?,
        val contactsInCount: Int?,
        val contactsOut: AppPreferences.IgnoreContactsMode?,
        val contactsOutCount: Int?,
    ) {
        companion object {
            /** Each field read on its own: a getter that throws gives `?` for that field only (design §2.2). Memory reads. */
            fun read(p: AppPreferences): Settings {
                val inMode = runCatching { p.getIgnoreContactsModeIncoming() }.getOrNull()
                val outMode = runCatching { p.getIgnoreContactsModeOutgoing() }.getOrNull()
                return Settings(
                    master = runCatching { p.getRecordingState().isRecordingAllowed }.getOrNull(),
                    calls = runCatching { p.isCarrierRecordingEnabled() }.getOrNull(),
                    autoIn = runCatching { p.isAutoRecordIncomingEnabled() }.getOrNull(),
                    autoOut = runCatching { p.isAutoRecordOutgoingEnabled() }.getOrNull(),
                    fromAnswer = runCatching { p.isRecordFromAnswerEnabled() }.getOrNull(),
                    minLenSeconds = runCatching { p.getMinDurationSeconds() }.getOrNull(),
                    anonIn = runCatching { p.isIgnoreAnonymousIncomingEnabled() }.getOrNull(),
                    crossCountryIn = runCatching { p.isIgnoreCrossCountryIncomingEnabled() }.getOrNull(),
                    crossCountryOut = runCatching { p.isIgnoreCrossCountryOutgoingEnabled() }.getOrNull(),
                    contactsIn = inMode,
                    contactsInCount = runCatching { listCount(inMode, p.getIgnoredContactsIncoming(), p.getRecordOnlyContactsIncoming()) }.getOrNull(),
                    contactsOut = outMode,
                    contactsOutCount = runCatching { listCount(outMode, p.getIgnoredContactsOutgoing(), p.getRecordOnlyContactsOutgoing()) }.getOrNull(),
                )
            }

            /** The size of the list the mode uses; null when the mode uses none (or could not be read). */
            private fun listCount(mode: AppPreferences.IgnoreContactsMode?, ignored: Set<String>, recordOnly: Set<String>): Int? = when (mode) {
                AppPreferences.IgnoreContactsMode.SELECTED -> ignored.size
                AppPreferences.IgnoreContactsMode.ONLY_SELECTED -> recordOnly.size
                else -> null
            }
        }

        /** `master=on calls=on auto=in:on,out:off fromAnswer=off minLen=0s anonIn=off xcIn=off xcOut=off contactsIn=OFF contactsOut=ONLY_SELECTED/3`. */
        fun render(): SafeLine = SafeLine.of(
            DecisionLines.PHONE_SETTINGS,
            onOff(master), onOff(calls), onOff(autoIn), onOff(autoOut),
            onOff(fromAnswer), minLenSeconds?.let { Arg.line(SafeLine.of(DecisionLines.PHONE_MIN_LEN, Arg.count(it))) } ?: unread(), onOff(anonIn),
            onOff(crossCountryIn), onOff(crossCountryOut),
            contacts(contactsIn, contactsInCount), contacts(contactsOut, contactsOutCount),
        )

        private fun word(t: DecisionLines): Arg = Arg.line(SafeLine.of(t))

        private fun unread(): Arg = word(DecisionLines.PHONE_UNREAD)

        private fun onOff(v: Boolean?): Arg = when (v) {
            true -> word(DecisionLines.PHONE_ON)
            false -> word(DecisionLines.PHONE_OFF)
            null -> unread()
        }

        private fun contacts(mode: AppPreferences.IgnoreContactsMode?, count: Int?): Arg = when (mode) {
            null -> unread()
            AppPreferences.IgnoreContactsMode.NONE -> word(DecisionLines.PHONE_CONTACTS_OFF)
            AppPreferences.IgnoreContactsMode.ALL -> word(DecisionLines.PHONE_CONTACTS_ALL)
            else -> Arg.line(SafeLine.of(DecisionLines.PHONE_CONTACTS_MODE_COUNT, Arg.code(mode), count?.let { Arg.count(it) } ?: unread()))
        }
    }

    /**
     * `phone call decision: NOT STARTED (master_off: recording is switched off in the app) dir=in callAt=… settings=[…]`.
     * [callAt] is the call's first broadcast this process saw, epoch ms; 0 when unknown (said as `?`).
     */
    fun line(code: Code, direction: RecordingDirection?, callAt: Long, settings: Settings, rule: Rule? = null): SafeLine {
        // The OFFER_QUIET cause names the rule that skipped the call, as a word of ours, or `?`.
        val cause: Arg = if (code == Code.OFFER_QUIET) {
            Arg.line(SafeLine.of(code.causeLine, rule?.let { Arg.line(SafeLine.of(it.wordLine)) } ?: Arg.line(SafeLine.of(DecisionLines.PHONE_UNREAD))))
        } else {
            Arg.line(SafeLine.of(code.causeLine))
        }
        val dir: DecisionLines = when (direction) {
            RecordingDirection.INCOMING -> DecisionLines.PHONE_DIR_IN
            RecordingDirection.OUTGOING -> DecisionLines.PHONE_DIR_OUT
            null -> DecisionLines.PHONE_UNREAD
        }
        val at: Arg = if (callAt > 0L) Arg.epochMs(callAt) else Arg.line(SafeLine.of(DecisionLines.PHONE_AT_UNKNOWN))
        return SafeLine.of(
            DecisionLines.PHONE_DECISION,
            Arg.line(SafeLine.of(code.wordLine)), cause, Arg.line(SafeLine.of(dir)), at, Arg.line(settings.render()),
        )
    }
}
