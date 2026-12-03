/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context

/**
 * Which network the pairing refresh may open its short listener (and write Wireless debugging) on (BabApps #496, round 2 security MEDIUM): one whose
 * BSSID the platform lets us read, and which is not open. An unreadable BSSID is not trusted, and the address-and-route signature the
 * "only during calls" probe falls back to is NOT used here: a café that happens to hand out the same private range as home would pass it.
 *
 * Note: without a location permission Android redacts the BSSID of every app ("02:00:00:00:00:00"), and CallVault holds none, so on such a phone no
 * network is trusted for the refresh and the hop never runs. That is the rule as decided; the report names the consequence.
 */
internal object PairingNetworkTrust {
    /** What the platform says about the Wi-Fi we are on; null where it cannot be read. */
    data class Facts(val bssid: String?, val securityType: Int?)

    private const val REDACTED_BSSID = "02:00:00:00:00:00"

    /**
     * WifiInfo.SECURITY_TYPE_*: only a network with real authentication counts (PSK 2, EAP 3, SAE 4, EAP WPA3 192-bit 5, WPA3 enterprise 9 and 10,
     * Passpoint 11 and 12, DPP 13). Unknown (-1), open (0), WEP (1), OWE (6, encrypted but anyone may join) and WAPI are out.
     */
    private val AUTHENTICATED = setOf(2, 3, 4, 5, 9, 10, 11, 12, 13)

    /** The trust store's key for this network (the same short hash of the BSSID the probe stores), or null when it cannot be trusted at all. */
    fun hashIfTrustable(facts: Facts): String? {
        val bssid = facts.bssid?.trim()?.takeIf { it.isNotEmpty() && it != REDACTED_BSSID } ?: return null
        if (facts.securityType == null || facts.securityType !in AUTHENTICATED) return null
        return RefusalLatchStore.hashOf(bssid).takeIf { it.isNotEmpty() }
    }

    @Suppress("DEPRECATION")
    fun current(context: Context): Facts = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return Facts(null, null)
        val infos = cm.allNetworks
            .filter { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
            .mapNotNull { cm.getNetworkCapabilities(it)?.transportInfo as? android.net.wifi.WifiInfo }
        val info = infos.singleOrNull() ?: return Facts(null, null) // two Wi-Fi networks at once: cannot tell which, so not trusted
        Facts(info.bssid, if (android.os.Build.VERSION.SDK_INT >= 31) info.currentSecurityType else null)
    }.getOrDefault(Facts(null, null))

    fun isTrusted(context: Context, store: DuringCallsTrustStore): Boolean {
        val hash = hashIfTrustable(current(context)) ?: return false
        return store.trustOf(hash) == DuringCallsWdPolicy.Trust.TRUSTED
    }
}
