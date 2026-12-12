/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * One access point to trust (BabApps #554): its address, lower case, and its network name as Android compares it (with the
 * quotes `WifiInfo.getSSID()` puts round it). The name is the user's network name: it travels app <-> recorder over the binder
 * only, is compared in memory, and never reaches a log line ([toString] names nothing).
 */
class TrustEntry(bssid: String, val ssid: String) {
    val bssid: String = bssid.lowercase()

    override fun equals(other: Any?): Boolean = other is TrustEntry && other.bssid == bssid && other.ssid == ssid
    override fun hashCode(): Int = bssid.hashCode() * 31 + ssid.hashCode()
    override fun toString(): String = "TrustEntry(**)"

    companion object {
        /** The quoted form Android stores and compares for a name read unquoted (scan results, the saved list). */
        fun quoted(plainSsid: String): String = "\"$plainSsid\""

        /** The name without the quotes Android adds, for comparing with scan output. */
        fun plain(ssid: String): String = if (ssid.length >= 2 && ssid.startsWith('"') && ssid.endsWith('"')) ssid.substring(1, ssid.length - 1) else ssid
    }
}

/**
 * Pure readers of the shell outputs #554 needs: `dumpsys adb` (the trusted list, the A17 `adb_wifi` section), `cmd wifi
 * list-scan-results` and `cmd wifi list-networks`. String scanning, no regex (the ICU traps of memory auto-approve-wifi-network-prompt
 * do not apply). Every reader answers null for output it cannot read, never "nothing".
 */
object WifiTrustParse {

    private const val ADB_DUMP_HEADER = "ADB MANAGER STATE"
    private const val BSSID_LENGTH = 17
    private const val HEX = "0123456789abcdefABCDEF"

    /** True when [s] is exactly `aa:bb:cc:dd:ee:ff`. */
    fun isBssid(s: String): Boolean = s.length == BSSID_LENGTH && s.indices.all { i ->
        if (i % 3 == 2) s[i] == ':' else s[i] in HEX
    }

    /**
     * Whether the network [identity] is on Android's trusted list in [dump]: its address is, or (Android 17, whose
     * `AdbKeyStore.isTrustedNetwork(bssid, ssid)` matches either; [byName]) its quoted name sits in the keystore field. Null
     * when the list could not be read.
     */
    fun isTrusted(dump: String?, identity: WifiIdentity, byName: Boolean): Boolean? {
        val trusted = WirelessDebuggingApproval.parseTrustedBssids(dump) ?: return null
        if (identity.bssid.lowercase() in trusted) return true
        return byName && keystoreHoldsName(WirelessDebuggingApproval.keystoreText(dump), identity.ssid)
    }

    /** The quoted name inside the keystore field's text. A name of two characters or less (`""`) never matches. */
    fun keystoreHoldsName(keystore: String?, quotedSsid: String): Boolean =
        keystore != null && quotedSsid.length > 2 && keystore.contains(quotedSsid)

    /**
     * The `adb_wifi` section of an Android 17 `dumpsys adb` (ADM17 :1770-1783): `adb_wifi {` then `enabled=true|false`. Null
     * when the dump has no such section (older Android, or the flag off) or cannot be read; the value of `enabled` otherwise,
     * or null when the section holds none.
     */
    fun adbWifiEnabled(dump: String?): Boolean? {
        val section = adbWifiSection(dump) ?: return null
        val at = section.indexOf("enabled=")
        if (at < 0) return null
        val value = section.substring(at + "enabled=".length).takeWhile { it.isLetter() }
        return when (value) { "true" -> true; "false" -> false; else -> null }
    }

    /** Whether the dump has an `adb_wifi` section at all: the reconnect-mode probe (design §4, never SDK_INT). Null when unreadable. */
    fun hasAdbWifiSection(dump: String?): Boolean? {
        if (dump == null || !dump.contains(ADB_DUMP_HEADER)) return null
        return adbWifiSection(dump) != null
    }

    private fun adbWifiSection(dump: String?): String? {
        if (dump == null) return null
        var from = 0
        while (from < dump.length) { // from only grows, so the search ends at the end of the dump
            val at = dump.indexOf("adb_wifi", from)
            if (at < 0) return null
            val after = dump.substring(at + "adb_wifi".length).trimStart(' ', '\t')
            if (after.startsWith("{") || after.startsWith("=")) {
                val open = dump.indexOf('{', at)
                if (open < 0) return null
                val close = dump.indexOf('}', open)
                return dump.substring(open + 1, if (close < 0) dump.length else close)
            }
            from = at + 1
        }
        return null
    }

    /**
     * `cmd wifi list-scan-results`: one row per access point, `BSSID Frequency RSSI Age SSID Flags`. Answers (address lower
     * case, plain name) pairs, de-duplicated; a row with no name (hidden network) is skipped. Null when the output is not a
     * scan list (refused, an error text, nothing).
     */
    fun scanResults(output: String?): List<Pair<String, String>>? {
        if (output == null || !output.contains("BSSID")) return null
        val rows = output.lineSequence().mapNotNull { scanRow(it) }.toList()
        return rows.distinctBy { it.first }
    }

    private fun scanRow(line: String): Pair<String, String>? {
        val tokens = line.trim().split(' ', '\t').filter { it.isNotEmpty() }
        if (tokens.size < 5 || !isBssid(tokens[0])) return null
        // After the address: frequency, RSSI, age. The name runs from the fifth token to the flags ("[...]") or the end.
        val rest = tokens.drop(4)
        val nameTokens = rest.takeWhile { !it.startsWith("[") }
        val name = nameTokens.joinToString(" ").trim()
        if (name.isEmpty()) return null
        return tokens[0].lowercase() to name
    }

    /**
     * `cmd wifi list-networks`: `Network Id  SSID  Security type`, one saved network per row. Answers the plain names; null
     * when the output is not that list.
     */
    fun savedNetworks(output: String?): Set<String>? {
        if (output == null) return null
        val lines = output.lineSequence().toList()
        if (lines.none { it.contains("Network Id") }) {
            // "No networks" is a list with nothing in it; anything else is not the list.
            return if (output.trim().startsWith("No networks")) emptySet() else null
        }
        return lines.mapNotNull { savedRow(it) }.toSet()
    }

    private fun savedRow(line: String): String? {
        val tokens = line.trim().split(' ', '\t').filter { it.isNotEmpty() }
        if (tokens.size < 3 || tokens[0].toIntOrNull() == null) return null
        return tokens.subList(1, tokens.size - 1).joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }

    /**
     * The same-name access points nearby (S3), and those of OTHER saved networks nearby (S4), with everything already
     * trusted and the current address removed (MEDIUM-2: lower case, no duplicates). Names are quoted as Android stores them.
     */
    fun candidates(
        scan: List<Pair<String, String>>?,
        saved: Set<String>?,
        current: WifiIdentity,
        trusted: Set<String>,
    ): Pair<List<TrustEntry>, List<TrustEntry>> {
        val rows = scan.orEmpty().filter { (b, _) -> b != current.bssid.lowercase() && b !in trusted }
        val currentPlain = TrustEntry.plain(current.ssid)
        val siblings = rows.filter { it.second == currentPlain }.map { TrustEntry(it.first, current.ssid) }
        val savedNearby = rows.filter { it.second != currentPlain && saved?.contains(it.second) == true }
            .map { TrustEntry(it.first, TrustEntry.quoted(it.second)) }
        return siblings.distinctBy { it.bssid } to savedNearby.distinctBy { it.bssid }
    }
}
