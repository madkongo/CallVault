/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The Telecom part of the normal-mode judge's `voipJudgeRead` (BabApps #579, design D6 and D23), in the recorder. Nothing is reused: every read
 * asks Telecom's gate (`isInCall`), then reads `dumpsys telecom` when the gate says a call is up, cannot be read, or the app asked for a fresh
 * read. The answer gives the app what it needs to learn whether this build's gate can be trusted:
 * - `tgate=none|in|unread`: the gate's word;
 * - `tongoing=`: the packages of calls in an ONGOING state (the states the gate counts), `-` for none, `unread`;
 * - `tself=`: those of them that are self-managed (`prop=[ self_mng]`; a line with no `prop=` word: not the telephony package), same words;
 * - `tmanaged=0|1|unread|-`: Telecom's `isInManagedCall`, read only when the gate is `in` (`-` otherwise).
 * Packages only: no dump text leaves the recorder.
 */
internal object VoipJudgeTelecom {

    /** The platform telephony package: the owner (`tpac`) of every carrier call. Never self-managed evidence. */
    const val TELEPHONY_PACKAGE = "com.android.phone"

    /** [tel]: the `tel=` value as `voipCallCandidates` gives it; [fields]: the `;tgate=…;tongoing=…;tself=…;tmanaged=…` suffix. */
    data class Read(val tel: String, val fields: String)

    private const val NONE = "-"

    fun read(fresh: Boolean, reads: VoipCallCandidates.Reads, left: () -> Long): Read {
        val inCall = if (left() > 0) reads.telecomInCall(minOf(VoipCallCandidates.TEL_GATE_CAP_MS, left())) else null
        val gate = when (inCall) { true -> "in"; false -> "none"; null -> VoipCallCandidates.UNREAD }
        // The gate says no call of any kind is up: no dump, unless the app asked to check the gate against one.
        if (inCall == false && !fresh) return Read(VoipCallCandidates.EMPTY, fields(gate, NONE, NONE, NONE))
        val dump = if (left() > 0) reads.telecomDump(minOf(VoipCallCandidates.TELECOM_CAP_MS, left())) else null
        val parsed = TelecomCalls.parse(dump)
        val managed = if (inCall == true) managedWord(reads, left) else NONE
        return Read(VoipCallCandidates.telecomFieldOf(parsed), fields(gate, ongoing(parsed, selfOnly = false), ongoing(parsed, selfOnly = true), managed))
    }

    private fun fields(gate: String, ongoing: String, self: String, managed: String) = ";tgate=$gate;tongoing=$ongoing;tself=$self;tmanaged=$managed"

    /** The ONGOING calls' packages ([selfOnly]: the self-managed ones), `-` when there are none, `unread` when the dump could not be read. */
    private fun ongoing(parsed: TelecomCalls.Parsed, selfOnly: Boolean): String = when (val r = parsed.result) {
        TelecomCalls.Result.Unread -> VoipCallCandidates.UNREAD
        TelecomCalls.Result.Empty -> NONE
        is TelecomCalls.Result.Read -> r.calls.filter { it.ongoing && (!selfOnly || isSelfManaged(it)) }
            .map { it.pkg }.distinct().joinToString(",").ifEmpty { NONE }
    }

    private fun isSelfManaged(call: TelecomCalls.Call): Boolean = call.selfManaged ?: (call.pkg != TELEPHONY_PACKAGE)

    private fun managedWord(reads: VoipCallCandidates.Reads, left: () -> Long): String {
        val managed = if (left() > 0) reads.telecomManaged(minOf(VoipCallCandidates.TEL_GATE_CAP_MS, left())) else null
        return when (managed) { true -> "1"; false -> "0"; null -> VoipCallCandidates.UNREAD }
    }
}
