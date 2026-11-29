/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

/** One always-on decision line: the decision point [site], the [key] whose change makes it new, and the typed [text] (BabApps #419, #484). */
data class WdDecisionLine(val site: String, val key: String, val text: SafeLine)

/** The keep-alive observer's verdicts on why Wireless debugging went off, as the always-on lines they produce. No network names. */
object WdOffVerdictLines {
    const val SITE_VERDICT = "wd-off-verdict"
    const val SITE_SETTLED = "wd-off-settled"

    private fun orNull(arg: Arg?): Arg = arg ?: WdWords.word(WdLines.WORD_NULL)

    fun offVerdict(
        verdict: WirelessDebuggingOffCause, msSinceLastOn: Long?, previouslySeenOn: Boolean?, wifi: WifiState, wifiLostRecently: Boolean,
        evidence: WdEvidence,
    ) = WdDecisionLine(
        SITE_VERDICT, verdict.name,
        SafeLine.of(
            WdLines.OV_OFF_VERDICT, Arg.code(verdict), orNull(msSinceLastOn?.let { Arg.ms(it) }), orNull(previouslySeenOn?.let { Arg.flag(it) }),
            Arg.code(wifi), Arg.flag(wifiLostRecently), Arg.line(WdWords.evidence(evidence)),
        ),
    )

    fun settledUser(enforced: Boolean, windowMs: Long) = WdDecisionLine(
        SITE_SETTLED, "USER|$enforced",
        SafeLine.of(if (enforced) WdLines.OV_SETTLED_USER_ENFORCED else WdLines.OV_SETTLED_USER_LEAVE, Arg.ms(windowMs)),
    )

    fun settledAndroid(settled: WirelessDebuggingSettledVerdict, linkChange: LinkChangeEvidence?) = WdDecisionLine(
        SITE_SETTLED, settled.name,
        if (settled == WirelessDebuggingSettledVerdict.ANDROID_SHUTDOWN) {
            SafeLine.of(WdLines.OV_SETTLED_SHUTDOWN, Arg.code(settled))
        } else {
            SafeLine.of(WdLines.OV_SETTLED_ANDROID, Arg.code(settled), linkChange?.let { WdWords.linkChange(it) } ?: WdWords.word(WdLines.WORD_NONE))
        },
    )

    /** An off nothing explains and nothing proves was the user's (BabApps #434): not held off, not switched on; the user is asked. */
    fun settledUnknown() = WdDecisionLine(SITE_SETTLED, "UNKNOWN", SafeLine.of(WdLines.OV_SETTLED_UNKNOWN))
}
