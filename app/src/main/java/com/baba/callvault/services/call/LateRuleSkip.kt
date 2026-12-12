/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SessionLines
import android.content.Intent

/**
 * A number proven for this call only after its start intent was sent (#265, H4; G03 design note §3.2).
 *
 * The call's locked details are never rewritten: the number goes to its own session field, and when a rule would have
 * skipped the call, the session notes `lateRuleSkip`. Both travel in the STOP intent sent at IDLE, a snapshot, so no
 * shared field is read later.
 *
 * **This batch (G03-B) only writes them.** Nothing reads them yet: the recording service's stop path is reshaped by
 * G02-C and `CallFacts` is G02-A's, so the read (and the `release(discard = true)` it leads to) is the follow-up batch
 * G03-B2. Until then the recording is published like any call, the record direction. A late number never deletes a
 * published file: no stand-in may use `discardSilentSelfManaged` or any delete after publishing (brief correction 2).
 */
object LateRuleSkip {
    const val EXTRA_LATE_RULE_SKIP = "com.baba.callvault.EXTRA_LATE_RULE_SKIP"
    const val EXTRA_LATE_NUMBER = "com.baba.callvault.EXTRA_LATE_NUMBER"

    /** The always-on line while the stop-path read does not exist (G03-B2). */
    fun waitingLine(rule: String): SafeLine = SafeLine.of(SessionLines.LATE_RULE_SKIP_WAITS, CarrierDecision.Rule.wordArg(rule))

    /**
     * The rule that would have skipped this call, or null.
     * Only for a call that was auto-recorded: a call that was offered (standby) has nothing to discard, and a manual
     * Record tap on it is never undone.
     */
    internal fun ruleSkip(autoRecorded: Boolean, late: AutoRecord): String? =
        late.ruleSkip?.takeIf { autoRecorded && !late.record }

    /** Writes the snapshot into the STOP intent; absent values are not written. */
    fun putStopExtras(intent: Intent, lateNumber: String?, lateRuleSkip: String?) {
        if (lateNumber != null) intent.putExtra(EXTRA_LATE_NUMBER, lateNumber)
        if (lateRuleSkip != null) intent.putExtra(EXTRA_LATE_RULE_SKIP, lateRuleSkip)
    }
}
