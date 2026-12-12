/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines

/**
 * The repair state of a raw recording as a word of ours for an always-on line (BabApps #484). The state is a string kept in a
 * note on the phone: its five fixed words, and `failed:` plus the name of a [RepairOutcome.Reason]. Anything else (a note from
 * another version, or one that was edited) is said to be unrecognised, never copied into the line.
 */
internal object RepairLogArgs {

    fun state(state: String?): Arg = Arg.line(
        when {
            state == null -> SafeLine.of(RescueLines.REPAIR_STATE_NOT_QUEUED)
            state == RepairState.PENDING -> SafeLine.of(RescueLines.REPAIR_STATE_PENDING)
            state == RepairState.UNVERIFIED -> SafeLine.of(RescueLines.REPAIR_STATE_UNVERIFIED)
            state == RepairState.PARTIAL -> SafeLine.of(RescueLines.REPAIR_STATE_PARTIAL)
            state == RepairState.SAVED_RAW -> SafeLine.of(RescueLines.REPAIR_STATE_SAVED_RAW)
            state.startsWith(RepairState.FAILED_PREFIX) -> failedReason(state.removePrefix(RepairState.FAILED_PREFIX))
                ?.let { SafeLine.of(RescueLines.REPAIR_STATE_FAILED, Arg.code(it)) }
                ?: SafeLine.of(RescueLines.REPAIR_STATE_UNRECOGNISED)
            else -> SafeLine.of(RescueLines.REPAIR_STATE_UNRECOGNISED)
        },
    )

    private fun failedReason(name: String): RepairOutcome.Reason? = RepairOutcome.Reason.entries.firstOrNull { it.name == name }
}
