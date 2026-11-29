/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class DecisionLines(override val text: String) : LogTemplate {
    PHONE_DECISION("phone call decision: {} ({}) dir={} callAt={} settings=[{}]"),
    PHONE_WORD_NOT_STARTED("NOT STARTED"),
    PHONE_WORD_RECORD("RECORD"),
    PHONE_WORD_RECORD_AT_ANSWER("RECORD_AT_ANSWER"),
    PHONE_WORD_OFFER("OFFER"),
    PHONE_WORD_OFFER_QUIET("OFFER_QUIET"),
    PHONE_CAUSE_MASTER_OFF("master_off: recording is switched off in the app"),
    PHONE_CAUSE_CALLS_OFF("calls_off: phone-call recording is off"),
    PHONE_CAUSE_RECORD("auto-record on for this direction"),
    PHONE_CAUSE_RECORD_AT_ANSWER("starts when the call is answered"),
    PHONE_CAUSE_OFFER("auto-record off for this direction; recorded only if Record is tapped"),
    PHONE_CAUSE_OFFER_QUIET("rule {}; recorded only if Record is tapped"),
    PHONE_RULE_ANONYMOUS("ignore-anonymous"),
    PHONE_RULE_CROSS_COUNTRY("ignore-cross-country"),
    PHONE_RULE_CONTACTS("ignore-contacts"),
    PHONE_RULE_RECORD_ONLY("record-only-selected"),
    PHONE_RULE_OTHER("another rule"),
    PHONE_DIR_IN("in"),
    PHONE_DIR_OUT("out"),
    PHONE_UNREAD("?"),
    PHONE_AT_UNKNOWN("?"),
    PHONE_ON("on"),
    PHONE_OFF("off"),
    PHONE_MIN_LEN("{}s"),
    PHONE_SETTINGS("master={} calls={} auto=in:{},out:{} fromAnswer={} minLen={} anonIn={} xcIn={} xcOut={} contactsIn={} contactsOut={}"),
    PHONE_CONTACTS_OFF("OFF"),
    PHONE_CONTACTS_ALL("ALL"),
    PHONE_CONTACTS_MODE_COUNT("{}/{}"),
    PHONE_OUTCOME_TOO_SHORT("phone call outcome: DISCARDED (too_short: {} ms under the {} s minimum) {}"),
    PHONE_VERDICT_STUB("call verdict for {}: {} (the header-only stub is not kept)"),
    PHONE_VERDICT("call verdict for {}: {}"),
    PHONE_SELF_MANAGED_DISCARDED("self-managed app call (Telecom: no managed call, audio mode in-communication, app-call recording off): its silent phone-call recording {} is discarded quietly, no notice; levels: {}"),
    PHONE_WAITING_UNDER_MINIMUM("{} waiting recording under the minimum duration ({} ms); discarded"),
    ;
    override val area get() = "DECISION"
}
