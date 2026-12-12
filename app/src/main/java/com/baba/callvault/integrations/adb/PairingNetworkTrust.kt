/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * Which network the pairing refresh may open its short listener on (BabApps #496, round 2 security MEDIUM; coordinator ruling 2b: no location
 * permission). Both signals are read as the SHELL over the connection CallVault already holds:
 *  - `cmd wifi status` names the access point we are on, unredacted (the shell holds the location permissions; measured on the OP9, OxygenOS 14,
 *    2026-10-21: see WirelessDebuggingApprovalTest) with its "Security type";
 *  - `dumpsys adb` holds Android's OWN per-network Wireless-debugging trust, the `<wifiAP bssid>` list ("Always allow on this network").
 * The network is trusted when its BSSID is on Android's list and its security needs authentication. Anything unreadable is not trusted, and there is
 * no fallback to addresses or routes. Only a hash of the BSSID is ever kept, and nothing here is logged but a closed code.
 */
internal object PairingNetworkTrust {
    /** What `cmd wifi status` says about the Wi-Fi we are on. */
    data class Facts(val bssid: String?, val securityType: Int?)

    private const val REDACTED_BSSID = "02:00:00:00:00:00"

    /** The security-type numbers are WifiInfo.SECURITY_TYPE_* (the shell prints the same constants). OSEN (10) is the online-sign-up network, an open one: not here. */
    private val AUTHENTICATED = setOf(2, 3, 4, 5, 9, 11, 12, 13)

    /** The trust store's key for this network (a short hash of the BSSID, as the probe stores), or null when it cannot be trusted at all. */
    fun hashIfTrustable(facts: Facts): String? {
        val bssid = facts.bssid?.trim()?.takeIf { it.isNotEmpty() && it != REDACTED_BSSID } ?: return null
        if (facts.securityType == null || facts.securityType !in AUTHENTICATED) return null
        return RefusalLatchStore.hashOf(bssid).takeIf { it.isNotEmpty() }
    }

    /** Why the listener may or may not be opened on this network (closed codes: nothing here names a network). */
    enum class Verdict { TRUSTED, NO_BSSID, OPEN_OR_UNKNOWN_SECURITY, NOT_IN_ANDROID_LIST, UNREADABLE, AMBIGUOUS }

    private const val BSSID_LABEL = "BSSID:"
    private const val SECURITY_LABEL = "Security type:"
    private val SECURITY by lazy { Regex("""Security type: (-?\d+)""") }

    private fun occurrences(text: String, label: String): Int {
        var n = 0
        var from = text.indexOf(label)
        while (from >= 0) { n++; from = text.indexOf(label, from + label.length) }
        return n
    }

    /**
     * The access point's name is chosen by whoever runs it and sits in the same line, before the BSSID and the security type. Text that looks like
     * either label inside it would be read as the real one, so a status that names a label more than once is refused whole (round 3, security R2).
     * A phone that prints a second Wi-Fi manager's line is refused the same way: not trusted, and said as AMBIGUOUS.
     */
    fun isAmbiguous(wifiStatus: String): Boolean = occurrences(wifiStatus, BSSID_LABEL) > 1 || occurrences(wifiStatus, SECURITY_LABEL) > 1

    /** The access point and security type of `cmd wifi status`; both null when there is no connected network it names, or the text is ambiguous. */
    fun factsOf(wifiStatus: String): Facts {
        if (isAmbiguous(wifiStatus)) return Facts(null, null)
        val identity = com.baba.callvault.server.WirelessDebuggingApproval.parseWifiStatus(wifiStatus)
        val security = SECURITY.find(wifiStatus)?.groupValues?.get(1)?.toIntOrNull()
        return Facts(identity?.bssid, security)
    }

    /** [wifiStatus] is `cmd wifi status`, [adbDump] is `dumpsys adb`; a null is a read that did not complete. */
    fun judge(wifiStatus: String?, adbDump: String?): Verdict {
        if (wifiStatus == null || adbDump == null) return Verdict.UNREADABLE
        val trusted = com.baba.callvault.server.WirelessDebuggingApproval.parseTrustedBssids(adbDump) ?: return Verdict.UNREADABLE
        if (isAmbiguous(wifiStatus)) return Verdict.AMBIGUOUS
        val facts = factsOf(wifiStatus)
        val bssid = facts.bssid ?: return Verdict.NO_BSSID
        if (hashIfTrustable(facts) == null) return Verdict.OPEN_OR_UNKNOWN_SECURITY
        return if (bssid.lowercase() in trusted) Verdict.TRUSTED else Verdict.NOT_IN_ANDROID_LIST
    }
}
