/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * What the recorder (as the shell) knows of the current Wi-Fi and Android's trusted list (BabApps #554, `trustSnapshot()`).
 * Every field that could not be read is null, never a default: a null is UNKNOWN to the app.
 *
 * [current] holds the network name: compared in memory only, never logged ([toString] says nothing private).
 */
class TrustSnapshot(
    val current: TrustEntry?,
    val trusted: Boolean?,
    /** Android serves Wireless debugging on this network now: `getAdbWirelessPort() > 0` (or the A17 dump when the port is unreadable). */
    val served: Boolean?,
    /** `adb_wifi_enabled` as the shell reads it: 1, 0, or null. */
    val wdSetting: Int?,
    /** The dump has an A17 `adb_wifi` section (reconnect behaviour); null when the dump could not be read. */
    val reconnectMode: Boolean?,
    /** 2 or 3: the argument count of `allowWirelessDebugging`; null when unknown. */
    val apiShape: Int?,
    /** How many access points the keystore holds; null when unreadable. */
    val entries: Int?,
    val siblings: List<TrustEntry>,
    val savedNearby: List<TrustEntry>,
    /** False when the scan or saved list could not be read (siblings and saved are then empty but unknown). */
    val nearbyReadable: Boolean,
) {
    override fun toString(): String =
        "TrustSnapshot(identity=${current != null}, trusted=$trusted, served=$served, wd=$wdSetting, reconnect=$reconnectMode, shape=$apiShape, " +
            "entries=$entries, siblings=${siblings.size}, saved=${savedNearby.size}, nearby=$nearbyReadable)"
}

/**
 * The answer of `allow`: per entry, whether it was read back in the keystore (null = the read-back failed, sf M8), and how many
 * allow calls Android itself refused or could not take ([callFailed], an entry that then reads false).
 */
class TrustAllowReply(val verified: List<Boolean?>, val refused: String?, val callFailed: Int = 0) {
    val verifiedCount: Int get() = verified.count { it == true }
    val unreadableCount: Int get() = verified.count { it == null }
    override fun toString(): String = "TrustAllowReply(n=${verified.size}, verified=$verifiedCount, unreadable=$unreadableCount, callFailed=$callFailed, refused=$refused)"
}

/**
 * The versioned text both sides speak over `wifiTrust(op, args)` (one AIDL slot, appended last). `v1;` first; fields
 * `key=value` joined by `;`; names hex-encoded UTF-8 so no byte of a name can break the format. Anything that does not
 * decode is null to the app: unknown, never "nothing".
 */
object WifiTrustWire {
    const val OP_SNAPSHOT = "snapshot"
    const val OP_IDENTITY = "identity"
    const val OP_ALLOW = "allow"
    const val OP_DISABLE_PROVEN = "disableProven"
    const val OP_GUARD = "guard"

    private const val V1 = "v1"

    fun hex(s: String): String = s.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

    fun unhex(h: String): String? {
        if (h.length % 2 != 0) return null
        val bytes = ByteArray(h.length / 2)
        for (i in bytes.indices) bytes[i] = (h.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null).toByte()
        return String(bytes, Charsets.UTF_8)
    }

    fun entry(e: TrustEntry): String = "${e.bssid}/${hex(e.ssid)}"

    fun entryOf(s: String): TrustEntry? {
        val bssid = s.substringBefore('/')
        if (!WifiTrustParse.isBssid(bssid)) return null
        val ssid = unhex(s.substringAfter('/', "")) ?: return null
        return TrustEntry(bssid, ssid)
    }

    private fun tri(b: Boolean?): String = when (b) { true -> "1"; false -> "0"; null -> "?" }
    private fun triOf(s: String?): Boolean? = when (s) { "1" -> true; "0" -> false; else -> null }

    fun encode(s: TrustSnapshot): String = listOf(
        V1,
        "cur=" + (s.current?.let { entry(it) } ?: ""),
        "trusted=" + tri(s.trusted),
        "served=" + tri(s.served),
        "wd=" + (s.wdSetting?.toString() ?: "?"),
        "reconnect=" + tri(s.reconnectMode),
        "shape=" + (s.apiShape?.toString() ?: "?"),
        "entries=" + (s.entries?.toString() ?: "?"),
        "sib=" + s.siblings.joinToString(",") { entry(it) },
        "saved=" + s.savedNearby.joinToString(",") { entry(it) },
        "nearby=" + tri(s.nearbyReadable),
    ).joinToString(";")

    fun decodeSnapshot(raw: String?): TrustSnapshot? {
        val f = fields(raw) ?: return null
        val cur = f["cur"] ?: return null
        return TrustSnapshot(
            current = if (cur.isEmpty()) null else entryOf(cur) ?: return null,
            trusted = triOf(f["trusted"]),
            served = triOf(f["served"]),
            wdSetting = f["wd"]?.toIntOrNull()?.takeIf { it == 0 || it == 1 },
            reconnectMode = triOf(f["reconnect"]),
            apiShape = f["shape"]?.toIntOrNull()?.takeIf { it == 2 || it == 3 },
            entries = f["entries"]?.toIntOrNull()?.takeIf { it >= 0 },
            siblings = entries(f["sib"]) ?: return null,
            savedNearby = entries(f["saved"]) ?: return null,
            nearbyReadable = triOf(f["nearby"]) == true,
        )
    }

    private fun entries(s: String?): List<TrustEntry>? {
        if (s.isNullOrEmpty()) return emptyList()
        return s.split(',').map { entryOf(it) ?: return null }
    }

    fun encodeAllow(r: TrustAllowReply): String =
        if (r.refused != null) "$V1;refused=${r.refused}" else "$V1;ver=" + r.verified.joinToString(",") { tri(it) } + ";cf=${r.callFailed}"

    fun decodeAllow(raw: String?): TrustAllowReply? {
        val f = fields(raw) ?: return null
        f["refused"]?.let { return TrustAllowReply(emptyList(), it.ifEmpty { "unknown" }) }
        val ver = f["ver"] ?: return null
        val cf = f["cf"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0 // an older recorder sends none
        return TrustAllowReply(if (ver.isEmpty()) emptyList() else ver.split(',').map { triOf(it) }, null, cf)
    }

    /** `v1;key=value;...` to a map, or null when the text is not v1. */
    fun fields(raw: String?): Map<String, String>? {
        val parts = raw?.split(';') ?: return null
        if (parts.firstOrNull() != V1) return null
        return parts.drop(1).filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') }
    }

    /** A yes/no/unknown answer (`disableProven`, `guard`): `v1;ok=1` / `v1;ok=0;why=<CODE>`. */
    fun encodeVerdict(ok: Boolean?, why: String?): String = "$V1;ok=${tri(ok)}" + (why?.let { ";why=$it" } ?: "")

    fun decodeVerdict(raw: String?): Pair<Boolean?, String?>? {
        val f = fields(raw) ?: return null
        return triOf(f["ok"]) to f["why"]
    }
}
