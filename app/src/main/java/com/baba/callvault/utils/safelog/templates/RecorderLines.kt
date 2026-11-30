/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class RecorderLines(override val text: String) : LogTemplate {
    UNTRUSTED_TEXT("{}"),
    VOIP_START_FAILED("{}"),
    RECORDER_TEXT_UNTRUSTED("the recorder's text is kept as skeletons: its APK did not match this install or could not be read"),
    RS_LEVEL_UNREADABLE("journal: the recorder's level could not be read ({}); this start uses the old method, the next one asks again"),
    RS_JOURNAL_OFF_OLD("journal: off reason=old_recorder"),
    RS_ECHO_FOUND("VoIP echo: far voice found in the mic {} ms late ({}); far side delayed to match"),
    RS_ECHO_FAILED("VoIP echo: aligner failed, far side left as captured for this call: {}"),
    RS_ECHO_ESTIMATE("{}ms peak {} x{}"),
    RS_ECHO_NONE("none"),
    RS_NC_RETAKE_FAILED("VoIP re-take: the fresh mic record failed to start ({}); keeping the current record, will try again"),
    RS_NC_AUDIT_FAILED("VoIP re-take: audit bookkeeping failed ({}); the swap itself went through"),
    RS_NC_QUIET_ENDED("VoIP near mic quiet after the call audio ended (mode left call mode at {}ms since capture start): no re-take"),
    RS_NC_MUTED("VoIP mic muted by the call app at {}ms since capture start"),
    RS_NC_UNMUTED("VoIP mic unmuted at {}ms since capture start (spell {}, {}ms muted so far, {} re-takes avoided)"),
    RS_NC_UNREADABLE("VoIP mic mute state unreadable; re-takes behave as before"),
    RS_UNKNOWN_Q("?"),
    RS_SRS_TIMED_OUT("did not finish in {} ms"),
    RS_SRS_BUSY("found an earlier scan still running"),
    RS_SRS_THREW("threw {}"),
    RS_SRS_NO_RESULT("gave no result"),
    RS_SRS_UNKNOWN_SOME("The stale-recorder clear {}: nothing more is killed and the rest is unknown ({} cleared and {} failed before it stopped)"),
    RS_SRS_UNKNOWN_NONE("The stale-recorder clear {}: nothing more is killed and the rest is unknown (nothing was killed)"),
    RS_SRS_SKIPPED("Skipped {} /proc entr(ies) that could not be read (ended mid-scan or refused)"),
    RS_SRS_LAUNCHERS("Not clearing {} launcher process(es) that only mention the recorder: [{}] (I am {})"),
    RS_SRS_FOREIGN("Not clearing {} process(es) under a uid no recorder runs as: [{}]"),
    RS_SRS_WITH_UID("{} uid={}"),
    RS_SRS_NONE("No other recorder processes to clear"),
    RS_SRS_CLEARING("Clearing {} other recorder process(es): [{}] (I am {}, parent {})"),
    RS_SRS_KILL_FAILED("Could not kill {}: {}"),
    RS_SRS_CHANGED("Not killing {} process(es) whose pid changed or unreadable since the scan: [{}]"),
    RS_SRS_DESC("pid={} ppid={} start={}s since boot argv={}"),
    RS_SDC_ORPHAN_ENDED("The growing session belongs to a call that is over; a different call is up now"),
    RS_SDC_CALL_UNREADABLE("call state unreadable; treating a growing session as a call in progress"),
    RS_SDC_FACTS("inCall={} orphanCallEnded={} staging={} ({}) hosts={}"),
    RS_SDC_UNKNOWN("unknown"),
    RS_SDC_NONE("none"),
    RS_SDC_HOSTS("Hosts(pids=[{}])"),
    RS_SDC_NOT_SPARING("Not sparing the recording daemon any more (its hand-over was refused or never came); killing it, its file may be unfinalised; {}"),
    RS_SDC_SPARED("A session is being recorded by a running daemon: not killing it, not launching another; {}"),
    RS_SDC_KILL_ORPHAN("killing a recording orphan; file will be unfinalised; rescue expected; {}"),
    RS_SDC_KILL_STALE("killing any stale daemon before the launch; {}"),
    RS_SDC_DETAIL_NO_SESSION("the app records no session"),
    RS_SDC_DETAIL_MISSING("file missing"),
    RS_SDC_DETAIL_AGE("age={}ms size={} size2={}"),
    RS_SDC_NA("n/a"),
    RS_EP_FACT("call_episodes={} unreadable={}"),
    RS_EP_END("Call episodes at session end: {}"),
    RS_EP_READ_FAILED("Call-episode sampler could not read the call signals: {}"),
    RS_EP_ANSWERED("Call answered sign at +{}s into the recording; {} pre-answer episode(s) not counted"),
    RS_EP_CANNOT_READ("Cannot read the call signal '{}'; an app call judged by this count reads cut off"),
    RS_EP_BEGAN("Call episode {} began at +{}s into the recording"),
    RS_EP_NOT_STARTED("Could not start the call-episode sampler ({}); an app call reads cut off"),
    RS_SET_READ_THREW("in-process settings read failed ({}); using the settings command, at most {} a day"),
    RS_SET_READ_TIMED_OUT("in-process settings read did not answer in time; using the settings command, at most {} a day"),
    RS_SIG_AUDIO_MODE("audio mode"),
    RS_SIG_PLAYBACK("voice-communication playback"),
    RS_SIG_ALL("call signals"),
    RS_SIG_FOREIGN("foreign voice-communication recorder"),
    RS_SIG_TELECOM("Telecom in-call flag"),
    RS_SIG_OTHER("<other>"),
    ;
    override val area get() = "RECORDER"
}
