/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class CallLines(override val text: String) : LogTemplate {
    CALL_LISTENER_REGISTERED("call listener: registered (post-boot window)"),
    CALL_LISTENER_FAILED("call listener: registration FAILED ({})"),
    MIC_READ_NONE("mic_read=none"),
    MIC_READ_UNREADABLE("mic_read=unreadable"),
    MIC_READ_DROPPED("mic_read=dropped(age_ms={})"),
    MIC_READ_OK("mic_read=ok(age_ms={})"),
    OTHER_REC_NONE("none"),
    OTHER_REC_LIST("[{}]"),
    OTHER_REC_NO_RECORDER("not read: no recorder connected"),
    OTHER_REC_BUSY("not read: an earlier read was still running"),
    OTHER_REC_TIMED_OUT("not read: the recorder did not answer in time"),
    OTHER_REC_EMPTY("not read: the recorder returned nothing"),
    OTHER_REC_FAILED("not read: the read failed ({})"),
    FGS_REFUSED("service start refused for {}: {} batteryExempt={}"),
    VERDICT_EVIDENCE("verdict={} path={} finish={} connected={} offset_source={} near_ch={} near_src={} measured_ms={}{} sides={} dead_ch={} zero_from_first_window={} tail_ms={} tail_covered_ms={} mute_spans={} hold_spans={} hold_unreadable_spans={} mic_access={} mic_reads={} read_fault_ms={} dropped_tail_ms={}{}"),
    VERDICT_VERIFIED("VERIFIED"),
    VERDICT_FAILED("FAILED {}"),
    VERDICT_FAILED_DETAIL("FAILED {} ({})"),
    VERDICT_NOT_CONNECTED("NOT_CONNECTED"),
    VERDICT_UNVERIFIED("UNVERIFIED {}"),
    VERDICT_DETAIL_TAIL_DROPPED("tail dropped"),
    VERDICT_DETAIL_READ_FAULTS("read faults"),
    VERDICT_DETAIL_OTHER("<detail>"),
    CONNECTED_YES("yes offset={}ms"),
    CONNECTED_NO("no"),
    WORD_UNKNOWN("unknown"),
    WORD_NONE("none"),
    WORD_EMPTY(""),
    WORD_CUT(" (cut)"),
    SIDES_NOT_MEASURED("not measured"),
    SIDES_MONO("not measurable (mono capture)"),
    SIDES_MEASURED("measured"),
    MIC_ACCESS_NOT_OFF("not off"),
    MIC_ACCESS_OFF("OFF at +{}ms"),
    MIC_MUTED_NOTE(" (the microphone was muted, by the user or another app)"),
    ;
    override val area get() = "CALL"
}
