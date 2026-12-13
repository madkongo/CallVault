/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class VoipJudgeLines(override val text: String) : LogTemplate {
    DET_KIND_LIVE("live"),
    DET_KIND_DUMP("dump"),
    DET_KIND_DUMP_NO_ANSWER("dump_no_answer"),
    DET_KIND_BINDER_THREW("binder_threw"),
    DET_KIND_NONE("none"),
    DET_PULL_SIGNAL("signal"),
    DET_SIG_TOKEN_WAIT("normal-mode app call check waits {} ms for the next pull token: the pull budget is spent"),
    DET_SIG_DUMP_FLOOR("normal-mode app call check waits {} ms: the next dumpsys audio is not due before then"),
    DET_SIG_UNSTABLE("normal-mode app call check {}: the call audio changed while the owners were read, so this answer is not remembered"),
    DET_SIG_REOPEN_FINAL("normal-mode app call was judged final, but new call audio appeared: checking again"),
    DET_SIG_UNPARSED("normal-mode app call audio: {} call-voice players have no readable id, so only their count is watched"),
    DET_HOST_HUNG("recorder host did not answer the audio dump in time, or is still busy with an earlier one: normal-mode app call checks wait for it"),
    DET_STALE_DROP("normal-mode app call check {} dropped: its candidate ended before it finished"),
    DET_SIG_UNKNOWN_STATE("normal-mode app call audio: a call-voice player has an unknown state word ({} letters), so it is counted as playing"),
    DET_KIND_CONTEXT("context"),
    DET_REC_CHECK_CONTRADICTED("normal-mode app call check: empty microphone holder list contradicts voice audio"),
    DET_REC_CHECK_VERIFY("normal-mode app call check: verification dump after 60 s"),
    DET_JUDGE_EPOCH("normal-mode app call check: audioserver epoch changed"),
    DET_JUDGE_HOUR("judge hour: owners {}, audio dumps {}, skipped {}, Telecom dumps {}, polls {}, new {}, joined {}, marks {}, host {}, epoch {}"),
    DET_JUDGE_F_EVENT("normal-mode app call check: fresh owners requested ({})"),
    DET_SIG_PIID_LOW("normal-mode app call check: previously unseen lower player id"),
    DET_JUDGE_UNSTARTED("normal-mode app call not started yet after 20 s (last: {})"),
    DET_CHECK_NO_CALL("no_call_by_recorder_check"),
    DET_TEL_GATE_UNREAD("normal-mode app call check {}: whether Telecom has a call could not be read, so the full Telecom dump was read"),
    DET_TEL_GATE_TRUSTED("normal-mode app call check: Telecom's in-call answer counted an app's own call on this system build, so it is trusted until the next system update"),
    DET_TEL_GATE_DISTRUSTED("normal-mode app call check: Telecom's in-call answer said no call twice, at least 10 s apart, while an app's call was listed, so every check on this system build reads the full Telecom list"),
    DET_REC_CHECK_OFF("normal-mode app call check: the recorder host's microphone-use list missed a {} recording its audio dump showed, so dumps are no longer skipped for this host"),
    DET_REC_CHECK_PUSH_DRIFT("normal-mode app call check: the recorder host's watched microphone-use list disagreed with a fresh read, so the host reads it on every check from now on"),
    DET_TEL_GATE_CAL_READ("Telecom gate calibration read after the app call started: {}"),
    DET_JUDGE_LINES_UNSAID("{} ({} earlier normal-mode check lines not written)"),
    ;
    override val area get() = "VOIP_JUDGE"
}
