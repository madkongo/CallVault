/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class OrphanLines(override val text: String) : LogTemplate {
    TR_APP_START("app start"),
    TR_PHONE_CALL_ENDED("phone call ended"),
    TR_CALL_END_CHECK("call end check"),
    TR_RESCUE_CHECK("rescue check"),
    TR_APP_CALL_START("app call start"),
    TR_APP_CALL_ENDED("app call ended"),
    TR_CALL_START_APP_CALL_MIX("call start, app-call mix"),
    TR_CALL_START_DAEMON("call start, daemon"),
    TR_CALL_START_HANDOFF("call start, handoff"),
    TR_CALL_START_APP_CALL_MIX_AFTER_WAITING("call start, app-call mix, after waiting"),
    TR_CALL_START_DAEMON_AFTER_WAITING("call start, daemon, after waiting"),
    TR_CALL_START_HANDOFF_AFTER_WAITING("call start, handoff, after waiting"),
    OS_NO_RECORDER("orphan session [{}]: no recorder connection; nothing to check"),
    OS_COULD_NOT_ASK("orphan session [{}]: could not ask the recorder whether it is recording; leaving it"),
    OS_NOT_RECORDING("orphan session [{}]: the recorder is not recording; no orphan"),
    OS_OWNED_TEARDOWN("orphan session [{}]: not recording but the session is still owned here (teardown in progress); not claiming its file"),
    OS_OWNED_HERE("orphan session [{}]: the recording is owned by this process; not an orphan"),
    OS_WATCH_OWNED("orphan session [{}]: the recorder's call watch holds a live session (state={}); left to the watch, never stopped here"),
    OS_WATCH_ENDING_STOP("orphan session [{}]: the call watch's session is ending and a new call starts; stopping it by its own id"),
    OS_WATCH_STOP_FAILED("orphan session [{}]: the call watch's ending session did not confirm its stop; this start reports busy"),
    OS_CALL_STATE_UNREADABLE("orphan session [{}]: could not read the call state; treating it as a call in progress"),
    OS_FACTS("callInProgress={} orphanStartedAt={} liveCallBeganAt={} orphanCallEnded={}"),
    OS_UNKNOWN("not read"),
    OS_MISSING("missing"),
    OS_KEEP_LIVE("orphan session [{}]: recorder is recording for a process that is gone, {}; keeping it, it may be the live call's own recording (Q25)"),
    OS_STOPPING("orphan session [{}]: recorder is recording for a process that is gone, {}; stopping it"),
    OS_STOP_FAILED("orphan session [{}]: stop FAILED (still recording={})"),
    OS_STOP_FAILED_WITH("orphan session [{}]: stop FAILED (still recording={} {})"),
    OS_STOPPED("orphan session [{}]: stopped; its file goes to the cut-off rescue under its own call's name"),
    OS_DETAIL(" [detail: {}]"),
    OS_DETAIL_NA(" [detail: n/a]"),
    OS_CUT_OFF_NOT_SHOWN("orphan session [{}]: app call judged cut off: its end is not shown (call in progress={}, orphanCallEnded={}){}"),
    OS_CUT_OFF_COUNT("orphan session [{}]: app call judged cut off: the recorder's call count is \"{}\", not one clean call (the file may span two calls){}"),
    OS_SAVED_IN_FULL("orphan session [{}]: app call judged saved in full: the recorder was still recording when it was stopped after the call ended, and saw exactly one call{}"),
    OS_NOT_MARKED_LATER_CALL("orphan session [{}]: not marked saved-in-full, a later call is in the call log (the file may span two calls)"),
    OS_NOT_MARKED_LOG_UNREADABLE("orphan session [{}]: not marked saved-in-full, the call log could not be read"),
    OS_OUTLASTS_STOPPED("orphan session [{}]: file outlasts its call by {} s (stopped that long after the call ended)"),
    OS_OUTLASTS_SELF("orphan session [{}]: file outlasts its call by {} s (the recorder stopped itself)"),
    OS_RESCUE_QUEUED("orphan session [{}]: instant rescue queued for {} (savedInFull={})"),
    OS_COULD_NOT_MARK_WAITS("orphan session [{}]: could not mark {} as stopped (no readable note); it waits for the quiet-wait rescue"),
    OS_COULD_NOT_MARK("orphan session [{}]: could not mark {} as stopped (no readable note)"),
    OS_NOT_FINISHED_BY_DAEMON("orphan session [{}]: {} is not a recording the daemon finished after its call ended (no self-stop word, or the call end is not shown); left to the quiet-wait rescue"),
    OS_DAEMON_STOPPED_ITSELF("orphan session [{}]: the recorder stopped {} itself after the call ended; instant rescue queued (savedInFull={})"),
    OS_NO_INSTANT_NO_FILE("orphan session: no instant rescue, no session file was recorded; the quiet-wait rescue covers it"),
    OS_NO_INSTANT_OWN_FILE("orphan session: no instant rescue, the recorded session file is the starting call's own; the quiet-wait rescue covers it"),
    OS_NO_INSTANT_FILE_GONE("orphan session: no instant rescue, the recorded session file is gone; the quiet-wait rescue covers it"),
    OS_SCHEDULED("orphan check scheduled for +{} s"),
    OS_RUNNING("orphan check running (late by {} ms)"),
    OS_ED_HEAD("episodes at {}"),
    OS_ED_NONE("none"),
    OS_ED_OFFSET("+{}s"),
    OS_ED_MORE("+{} more"),
    OS_ED_ANSWERED("answered at +{}s (dropped {})"),
    OS_ED_UNREADABLE("unreadable: {}"),
    OS_ED_UNSUPPORTED("unsupported: {}"),
    OS_ED_UNREADABLE_ITEM("{}@+{}s"),
    OS_ED_SAMPLER("sampler={}"),
    OS_ED_SAMPLER_NOT_STARTED("not started"),
    OS_ED_SAMPLER_OK("ok"),
    OS_ED_SAMPLER_FAILED("failed"),
    ;
    override val area get() = "ORPHAN"
}
