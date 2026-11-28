/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

/**
 * An address as its class only (BabApps #484, design W3-G12B2 §1.2 `host`, security L1): a strict parse of the WHOLE
 * string, which never throws and never echoes its input. An IPv4 dotted quad or an IPv6 literal (an IPv4-mapped one is
 * judged by its IPv4 part; a `%zone` is dropped, never printed) becomes `<ip:private|public|linklocal|cgnat|loopback>`;
 * `127.0.0.1`, `::1` and `0.0.0.0` are kept as they are; anything else (a host name, `1.2.3.4:5555`, `192.168.1.5 Dana`)
 * is `<host>`.
 */
object HostClass {

    const val PRIVATE = "<ip:private>"
    const val PUBLIC = "<ip:public>"
    const val LINK_LOCAL = "<ip:linklocal>"
    const val CGNAT = "<ip:cgnat>"
    const val LOOPBACK = "<ip:loopback>"
    const val OTHER = "<host>"

    private val KEPT = setOf("127.0.0.1", "::1", "0.0.0.0")

    /** Everything [of] can print. */
    val OUTPUTS: Set<String> = setOf(PRIVATE, PUBLIC, LINK_LOCAL, CGNAT, LOOPBACK, OTHER) + KEPT

    private const val MAX_CHARS = 64

    fun of(text: String): String = try {
        when {
            text.isEmpty() || text.length > MAX_CHARS -> OTHER
            text in KEPT -> text
            else -> v4(text)?.let(::classOfV4) ?: classOfV6(text) ?: OTHER
        }
    } catch (_: Exception) {
        OTHER
    }

    /** The four octets of a strict dotted quad (1-3 digits each, 0..255), else null. */
    private fun v4(text: String): IntArray? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            val n = p.toInt()
            if (n > 255) return null
            out[i] = n
        }
        return out
    }

    private fun classOfV4(o: IntArray): String {
        val (a, b) = o[0] to o[1]
        return when {
            o.all { it == 0 } -> "0.0.0.0"
            a == 127 -> if (o[1] == 0 && o[2] == 0 && o[3] == 1) "127.0.0.1" else LOOPBACK
            a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) -> PRIVATE
            a == 169 && b == 254 -> LINK_LOCAL
            a == 100 && b in 64..127 -> CGNAT
            else -> PUBLIC
        }
    }

    /** The class of a strict IPv6 literal (with an optional zone, dropped), or null when [text] is not one. */
    private fun classOfV6(text: String): String? {
        val zoneAt = text.indexOf('%')
        val zone = if (zoneAt >= 0) text.substring(zoneAt + 1) else null
        if (zone != null && (zone.isEmpty() || !zone.all { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '.' || it == '-' })) return null
        val addr = if (zoneAt >= 0) text.substring(0, zoneAt) else text
        val groups = v6Groups(addr) ?: return null
        return when {
            groups.all { it == 0 } -> OTHER
            groups.take(7).all { it == 0 } && groups[7] == 1 -> if (zone == null) "::1" else LOOPBACK
            groups.take(5).all { it == 0 } && groups[5] == 0xffff -> classOfV4(intArrayOf(groups[6] shr 8, groups[6] and 0xff, groups[7] shr 8, groups[7] and 0xff))
            groups[0] and 0xffc0 == 0xfe80 -> LINK_LOCAL
            groups[0] and 0xfe00 == 0xfc00 -> PRIVATE
            else -> PUBLIC
        }
    }

    /** The eight 16-bit groups of [addr] (`::` at most once, an IPv4 tail allowed), or null. */
    private fun v6Groups(addr: String): IntArray? {
        if (addr.count { it == ':' } < 2) return null
        val halves = addr.split("::")
        if (halves.size > 2) return null
        fun groupsOf(part: String, last: Boolean): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val out = ArrayList<Int>()
            val pieces = part.split(':')
            for ((i, g) in pieces.withIndex()) {
                if (last && i == pieces.lastIndex && g.contains('.')) {
                    val o = v4(g) ?: return null
                    out += (o[0] shl 8) or o[1]
                    out += (o[2] shl 8) or o[3]
                } else {
                    if (g.isEmpty() || g.length > 4 || !g.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                    out += g.toInt(16)
                }
            }
            return out
        }
        val head = groupsOf(halves[0], last = halves.size == 1) ?: return null
        if (halves.size == 1) return if (head.size == 8) head.toIntArray() else null
        val tail = groupsOf(halves[1], last = true) ?: return null
        val missing = 8 - head.size - tail.size
        if (missing < 1) return null
        return (head + List(missing) { 0 } + tail).toIntArray()
    }
}
