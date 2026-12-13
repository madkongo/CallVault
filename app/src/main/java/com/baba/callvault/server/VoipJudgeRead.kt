/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * `voipJudgeRead(flags)` in the recorder (BabApps #579, design D23): the `v1;` live lists with nothing excluded, plus what [flags] ask for.
 * Pure over its reads, so a test gives it fakes; [VoipCallCandidatesReads.judgeAnswer] gives it the phone's.
 */
internal object VoipJudgeRead {

    /** Telecom through its gate: a dump only when the gate says a call is up or cannot be read. */
    const val TELECOM = 1

    /** Telecom from a fresh dump whatever the gate says (the gate is still read and reported). */
    const val TELECOM_FRESH = 2

    /** The running RECORD_AUDIO holders. */
    const val REC_OPS = 4

    /** The first RECORDER_API_LEVEL that has `voipJudgeRead`. */
    const val SINCE_LEVEL = 6

    /**
     * [recordOps] null: this host cannot read the holders, so a REC_OPS ask answers `rec=unread` (the app then dumps, never "no call").
     * [epoch] is stamped last, after every read (addendum r7a L3); null only in tests that do not look at it.
     */
    fun compose(
        flags: Int,
        hostUid: Int,
        reads: VoipCallCandidates.Reads,
        faults: VoipCallCandidates.Faults = VoipCallCandidates.NO_FAULTS,
        recordOps: RecordOps? = null,
        epoch: AudioServerEpoch? = null,
    ): String {
        val before = epoch?.field()
        val ask = if (flags and TELECOM_FRESH != 0) VoipCallCandidates.TelAsk.FRESH else VoipCallCandidates.TelAsk.GATED
        val telecom = flags and (TELECOM or TELECOM_FRESH) != 0
        val base = VoipCallCandidates.collect(emptySet(), telecom, hostUid, reads, faults, ask = ask)
        val needsDump = base.contains(";cap=unread") || base.contains(";play=unread")
        val rec = if (flags and REC_OPS == 0 || !needsDump) "" else recordOps?.let { runCatching { it.field(hostUid) }.getOrNull() } ?: ";rec=unread"
        val aepoch = epoch?.let { runCatching { it.field() }.getOrNull() }.orEmpty()
        if (before != null && before != aepoch) return "v1$aepoch"
        return base + rec + aepoch
    }
}
