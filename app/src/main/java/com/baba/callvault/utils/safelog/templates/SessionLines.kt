/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class SessionLines(override val text: String) : LogTemplate {
    SESSION_UNEXPECTED_FAILURE("call session: unexpected failure in call session, the app was kept running: {}"),
    OUTCOME_UNANSWERED_ENDED("phone call outcome: NOT STARTED (unanswered: ended while waiting for the answer)"),
    ORPHAN_CHECK_SCHEDULED("orphan check scheduled for +{} s"),
    ORPHAN_CHECK_RUNNING("orphan check running (late by {} ms)"),
    CALL_END_CHECK_QUEUED("call end check queued in {} s (a recording may be orphaned)"),
    CALL_END_CHECK_NOT_QUEUED("call end check not queued (the recorder is idle, unreachable or owned here)"),
    NUMBER_LATE_IGNORED("number: proven after the start, but the call already has one; ignored"),
    NUMBER_LATE_KEPT("number: proven after the start; kept apart from the call's details"),
    LATE_RULE_SKIP_WAITS("late rule skip {}: waits for the stop-path read (G02)"),
    NUMBER_KIND("number: {}"),
    NUM_KNOWN("known"),
    NUM_WITHHELD("withheld"),
    NUM_UNKNOWN_NOT_YET("unknown(not_yet)"),
    NUM_UNKNOWN_NO_PERMISSION("unknown(no_permission)"),
    NUM_UNKNOWN_NOT_PROVEN("unknown(not_proven)"),
    RULES_FALLBACK_ON_MAIN("rules: fallback on main (the session's details changed meanwhile)"),
    RULE_SKIP_QUIET_STANDBY("rule skip {}: quiet standby"),
    RULE_NOT_APPLIED_NUMBER("rule {} not applied: number {}"),
    RULE_INPUTS_UNREADABLE("rule inputs: permissions unreadable ({}); rules may not apply"),
    RULE_INPUT_NO_CONTACTS("rule ignore-contacts=ALL not applied: no contacts permission"),
    RULE_INPUT_NO_CALL_LOG("rule number rules not applied: no call-log permission"),
    RULE_RECORD_ONLY_NOT_APPLIED("rule record-only-selected not applied: number {}"),
    RULE_CONTACT_FILTER_UNREADABLE("rule contact-filter {}: unreadable; recorded; distribution frozen"),
    RULE_IGNORE_SELECTED_UNSURE("rule ignore-selected: match unsure; recorded"),
    RULE_RECORD_ONLY_UNSURE("record-only: match unsure"),
    LINE_WITH_REGION("{} region={}"),
    MATCH_GUESS("number match: region {} is a guess; different read as unsure"),
    MATCH_COLD("number match: number data not loaded yet; unsure"),
    MATCH_LIBRARY_NOT_LOADED("number match: library unavailable (not loaded)"),
    MATCH_LIBRARY_UNAVAILABLE("number match: library unavailable ({})"),
    RULE_ANONYMOUS_WORD("ignore-anonymous"),
    RULE_CROSS_COUNTRY_WORD("ignore-cross-country"),
    DEBUG_FLOOD_LINE("debug fault: always-on flood line"),
    START_REFUSED_RESEND("M6: the call's start was refused; it is sent once more at the next phone-state change"),
    START_REFUSED_GIVE_UP("M6: the call's start was refused again; no more re-sends for this call"),
    START_UNHANDLED_RESENT("M6: the call's start was not handled by the recording service within {} ms; sent once more ({})"),
    WORD_TAKEN("taken"),
    WORD_REFUSED("refused"),
    RECORD_FROM_ANSWER("record from answer: started after {} polls: {} (state={}, elapsed={} ms)"),
    WORD_NULL("null"),
    BROADCAST_PROVEN("number: broadcast proven for this call ({})"),
    BROADCAST_NOT_PROVEN("number: broadcast not proven for this call ({})"),
    STATE_EXTRA_MISSING("phone state broadcast without its state extra: read as unknown and ignored; the call and its recording go on"),
    STATE_IDLE("IDLE"),
    STATE_RINGING("RINGING"),
    STATE_OFFHOOK("OFFHOOK"),
    CHECK_NOT_SYNCED("not synced since restart"),
    CHECK_EPISODE("episode"),
    CHECK_PHASE("phase"),
    CHECK_WAITING_CALL("waiting call"),
    CHECK_AGE("age"),
    START_NOTICE_NOT_POSTED("could not post the start-refused notice: {}"),
    SETUP_NEEDS_BATTERY_EXEMPTION("Q53: keepAlive=not-running batteryExempt=false sdk={}: Home asks for the battery exemption"),
    STOP_FALLBACK_DONE("stop fallback stopService: done"),
    STOP_FALLBACK_REFUSED("stop fallback stopService: refused {}"),
    WHY_NO_HOST("no recorder host to ask"),
    WHY_NO_STATE("no call state readable from the host"),
    WHY_WAITED_OUT("waited the whole wait without an answer"),
    WHY_ANSWERED("call answered"),
    ;
    override val area get() = "SESSION"
}
