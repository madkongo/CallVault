/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** One always-on decision line: the decision point [site], the [key] whose change makes it new, and the [text] (BabApps #419). */
data class WdDecisionLine(val site: String, val key: String, val text: String)

/** The keep-alive observer's verdicts on why Wireless debugging went off, as the always-on lines they produce. No network names. */
object WdOffVerdictLines {
    const val SITE_VERDICT = "wd-off-verdict"
    const val SITE_SETTLED = "wd-off-settled"

    fun offVerdict(verdict: WirelessDebuggingOffCause, msSinceLastOn: Long?, previouslySeenOn: Boolean?, wifi: WifiState, wifiLostRecently: Boolean) =
        WdDecisionLine(
            SITE_VERDICT, verdict.name,
            "Wireless debugging off, verdict=$verdict (ms since last on=$msSinceLastOn, previous value on=$previouslySeenOn, " +
                "wifi=$wifi, wifi lost recently=$wifiLostRecently)",
        )

    fun settledUser(enforced: Boolean, windowMs: Long) = WdDecisionLine(
        SITE_SETTLED, "USER|$enforced",
        "Wireless debugging switched off by hand (no Wi-Fi link change within $windowMs ms of it, or the screen was on); " +
            if (enforced) "the override setting is on, so CallVault may switch it back on" else "CallVault will leave it off",
    )

    fun settledAndroid(settled: WirelessDebuggingSettledVerdict, linkChange: String?) = WdDecisionLine(
        SITE_SETTLED, settled.name,
        if (settled == WirelessDebuggingSettledVerdict.ANDROID_SHUTDOWN) {
            "Wireless debugging went off and the phone began shutting down ($settled); Android's doing, not the user's, so the restore rules may switch it back on"
        } else {
            "Wireless debugging went off and Wi-Fi changed around it ($settled; link change: ${linkChange ?: "none"}); Android's doing, not the user's, so the restore rules may switch it back on"
        },
    )

    /** An off nothing explains and nothing proves was the user's (BabApps #434): not held off, not switched on; the user is asked. */
    fun settledUnknown() = WdDecisionLine(
        SITE_SETTLED, "UNKNOWN",
        "Wireless debugging went off and nothing proves who did it (no evidence of the user, of Android or of another tool); CallVault writes nothing and asks the user",
    )
}
