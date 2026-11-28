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

/**
 * A phone call's one decision line (G12-A1, design §2.2, N2-087, BabApps #442): what CallSessionManager decided for the call,
 * and the settings that applied at that moment, so "why was my call not recorded?" is answered with debug logging off (CH11).
 *
 * Pure, and typed so the line can hold no person: every value it renders is an enum, a number, a Boolean or a literal. The
 * rule is mapped to a literal ([Rule]); the contact lists are counts; the call's time is epoch ms under a key ending in `At`,
 * which the redactor keeps (design §0).
 */
object CarrierDecision {

    private const val NOT_STARTED = "NOT STARTED"

    enum class Code(val word: String, val key: String, val why: String) {
        MASTER_OFF(NOT_STARTED, "master_off", "recording is switched off in the app"),
        CALLS_OFF(NOT_STARTED, "calls_off", "phone-call recording is off"),
        RECORD("RECORD", "record", "auto-record on for this direction"),
        RECORD_AT_ANSWER("RECORD_AT_ANSWER", "record_at_answer", "starts when the call is answered"),
        OFFER("OFFER", "offer", "auto-record off for this direction; recorded only if Record is tapped"),
        OFFER_QUIET("OFFER_QUIET", "offer_quiet", "recorded only if Record is tapped"),
    }

    /** The rule that skipped a call ([AutoRecord.ruleSkip]), as a literal. */
    enum class Rule(val text: String) {
        ANONYMOUS(AutoRecord.RULE_ANONYMOUS),
        CROSS_COUNTRY(AutoRecord.RULE_CROSS_COUNTRY),
        CONTACTS(AutoRecord.RULE_CONTACTS),
        RECORD_ONLY(AutoRecord.RULE_RECORD_ONLY),
        OTHER("another rule"),
        ;

        companion object {
            fun of(ruleSkip: String?): Rule? = ruleSkip?.let { skip -> entries.firstOrNull { it.text == skip } ?: OTHER }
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
        fun render(): String =
            "master=${onOff(master)} calls=${onOff(calls)} auto=in:${onOff(autoIn)},out:${onOff(autoOut)} " +
                "fromAnswer=${onOff(fromAnswer)} minLen=${minLenSeconds?.let { "${it}s" } ?: "?"} anonIn=${onOff(anonIn)} " +
                "xcIn=${onOff(crossCountryIn)} xcOut=${onOff(crossCountryOut)} " +
                "contactsIn=${contacts(contactsIn, contactsInCount)} contactsOut=${contacts(contactsOut, contactsOutCount)}"

        private fun onOff(v: Boolean?): String = when (v) {
            true -> "on"
            false -> "off"
            null -> "?"
        }

        private fun contacts(mode: AppPreferences.IgnoreContactsMode?, count: Int?): String = when (mode) {
            null -> "?"
            AppPreferences.IgnoreContactsMode.NONE -> "OFF"
            AppPreferences.IgnoreContactsMode.ALL -> "ALL"
            else -> "${mode.name}/${count ?: "?"}"
        }
    }

    /**
     * `phone call decision: NOT STARTED (master_off: recording is switched off in the app) dir=in callAt=… settings=[…]`.
     * [callAt] is the call's first broadcast this process saw, epoch ms; 0 when unknown (said as `?`).
     */
    fun line(code: Code, direction: RecordingDirection?, callAt: Long, settings: Settings, rule: Rule? = null): String {
        val why = if (code == Code.OFFER_QUIET) "rule ${rule?.text ?: "?"}; ${code.why}" else code.why
        val dir = when (direction) {
            RecordingDirection.INCOMING -> "in"
            RecordingDirection.OUTGOING -> "out"
            null -> "?"
        }
        val at = if (callAt > 0L) callAt.toString() else "?"
        // A NOT STARTED names its cause key (master_off, calls_off); the other words are their own key (design §2.2's table).
        val cause = if (code.word == NOT_STARTED) "${code.key}: $why" else why
        return "phone call decision: ${code.word} ($cause) dir=$dir callAt=$at settings=[${settings.render()}]"
    }
}
