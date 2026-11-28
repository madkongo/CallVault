/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

/**
 * Where a plain-http host is (W3-G13 §2.5, §16.5, §17.6; N2-151). A hand parser, no regex (checklist Q33).
 *
 * - [HostClass.LOOPBACK]: 127/8, `::1` (bracketed or not), and `localhost` only when it resolves to loopback and nothing
 *   else (security r1 LOW-4: the name is a hosts-file entry, not a promise). This phone; http there never asks. Limit (security r4 note): another
 *   app on this phone could listen on that port ("loopback squatting"); http to loopback never leaves the phone, so the
 *   key it carries reaches at most an app on the same phone the user already runs.
 * - [HostClass.PRIVATE]: 10/8, 172.16/12, 192.168/16, 169.254/16, 100.64/10 (Tailscale and other CGNAT VPNs), `fc00::/7`,
 *   `fe80::/10`. A device on some network: the same address on another network is another device, so the OK is per network.
 * - [HostClass.NEEDS_CONSENT]: any other literal (0.0.0.0/8 and multicast included: never PRIVATE), or a name that resolves
 *   to any address outside the ranges above.
 * - [HostClass.REFUSED]: unparsable, or a non-canonical IPv4 form (`167772161`, `10.1`, octal or hex parts), which bionic's
 *   resolver would accept as an address we never classified.
 * - [HostClass.UNRESOLVED]: a name whose lookup failed or timed out: the request fails as today's network error (retried by
 *   the existing policy), never a consent ask and never a send.
 *
 * Host names are resolved by the caller's [Resolver] (bounded, never on a call path) and classified on every send: the OS
 * caches the lookup, and a name that later resolves public needs consent then. Limit: a party that controls the user's DNS
 * could answer differently between this check and the connect; that party is already on the path plain http exposes.
 */
object CleartextHost {

    enum class HostClass { LOOPBACK, PRIVATE, NEEDS_CONSENT, REFUSED, UNRESOLVED }

    /** A name's addresses (4 or 16 bytes each), or null when the lookup failed or timed out. */
    fun interface Resolver {
        fun addresses(host: String): List<ByteArray>?
    }

    /** [host] as a URL gives it (IPv6 may come in brackets). */
    fun classify(host: String, resolver: Resolver): HostClass {
        val h = bare(host)
        if (h.isEmpty()) return HostClass.REFUSED
        literal(h)?.let { return it }
        if (!isHostName(h)) return HostClass.REFUSED
        val addresses = resolver.addresses(h)?.takeIf { it.isNotEmpty() } ?: return HostClass.UNRESOLVED
        val classes = addresses.map { ofAddress(it) }
        return when {
            h == LOCALHOST && classes.all { it == HostClass.LOOPBACK } -> HostClass.LOOPBACK
            classes.all { it == HostClass.LOOPBACK || it == HostClass.PRIVATE } -> HostClass.PRIVATE
            else -> HostClass.NEEDS_CONSENT
        }
    }

    /** [host] without the brackets a URL puts around an IPv6 literal, lower-cased. */
    fun bare(host: String): String = host.trim().removePrefix("[").removeSuffix("]").lowercase()

    /**
     * The class of an address literal, [HostClass.REFUSED] for a non-canonical IPv4 form, or null when [h] is not a literal
     * at all (a host name).
     */
    fun literal(h: String): HostClass? {
        if (h.contains(':')) return ipv6(h)?.let { ofAddress(it) } ?: HostClass.REFUSED
        if (h.all { it.isDigit() || it == '.' } || looksNumeric(h)) {
            val v4 = canonicalIpv4(h) ?: return HostClass.REFUSED
            return ofAddress(v4)
        }
        return null
    }

    /** A name made only of letters, digits, `-` and `.`, with no empty label. Anything else cannot be a host we send to. */
    private fun isHostName(h: String): Boolean {
        if (h.length > MAX_NAME) return false
        val labels = h.removeSuffix(".").split('.')
        return labels.all { l -> l.isNotEmpty() && l.length <= MAX_LABEL && l.all { it.isLetterOrDigit() && it.code < ASCII_END || it == '-' } }
    }

    /** `0x0a.1.2.3`, `012.1.2.3` and the like: numeric parts in another base, which only a resolver would read. */
    private fun looksNumeric(h: String): Boolean = h.split('.').all { p -> p.isNotEmpty() && (p.all(Char::isDigit) || p.startsWith("0x")) }

    /** Exactly four decimal parts 0-255, no leading zero (other than "0"); else null. */
    private fun canonicalIpv4(h: String): ByteArray? {
        val parts = h.split('.')
        if (parts.size != IPV4_PARTS) return null
        val out = ByteArray(IPV4_PARTS)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > MAX_OCTET_DIGITS || !p.all(Char::isDigit)) return null
            if (p.length > 1 && p[0] == '0') return null
            val v = p.toInt()
            if (v > MAX_OCTET) return null
            out[i] = v.toByte()
        }
        return out
    }

    /** RFC 4291 text form (with `::` and an optional embedded dotted IPv4 tail), or null. No zone ids. */
    private fun ipv6(h: String): ByteArray? {
        if (h.contains('%')) return null
        val doubleColon = h.indexOf("::")
        if (doubleColon >= 0 && h.indexOf("::", doubleColon + 1) >= 0) return null
        val head = if (doubleColon >= 0) h.substring(0, doubleColon) else h
        val tail = if (doubleColon >= 0) h.substring(doubleColon + 2) else ""
        val headGroups = groups(head) ?: return null
        val tailGroups = groups(tail) ?: return null
        val total = headGroups.size + tailGroups.size
        if (doubleColon < 0 && total != IPV6_GROUPS) return null
        if (doubleColon >= 0 && total > IPV6_GROUPS - 1) return null
        val all = headGroups + List(IPV6_GROUPS - total) { 0 } + tailGroups
        val out = ByteArray(IPV6_BYTES)
        for ((i, g) in all.withIndex()) {
            out[2 * i] = (g ushr BYTE_BITS).toByte()
            out[2 * i + 1] = (g and BYTE_MASK).toByte()
        }
        return out
    }

    /** Colon-separated hex groups; a last part with dots is an IPv4 tail worth two groups. Null when malformed. */
    private fun groups(s: String): List<Int>? {
        if (s.isEmpty()) return emptyList()
        val parts = s.split(':')
        val out = ArrayList<Int>(parts.size + 1)
        for ((i, p) in parts.withIndex()) {
            if (p.contains('.')) {
                if (i != parts.lastIndex) return null
                val v4 = canonicalIpv4(p) ?: return null
                out += ((v4[0].toInt() and BYTE_MASK) shl BYTE_BITS) or (v4[1].toInt() and BYTE_MASK)
                out += ((v4[2].toInt() and BYTE_MASK) shl BYTE_BITS) or (v4[3].toInt() and BYTE_MASK)
                continue
            }
            if (p.isEmpty() || p.length > MAX_HEX_DIGITS || !p.all { it.isDigit() || it in 'a'..'f' }) return null
            out += p.toInt(HEX)
        }
        return out
    }

    /** The class of a raw address (4 or 16 bytes). An IPv4-mapped IPv6 address is classed by its IPv4. */
    fun ofAddress(a: ByteArray): HostClass = when (a.size) {
        IPV4_PARTS -> ofIpv4(a.map { it.toInt() and BYTE_MASK })
        IPV6_BYTES -> ofIpv6(a.map { it.toInt() and BYTE_MASK })
        else -> HostClass.REFUSED
    }

    private fun ofIpv4(o: List<Int>): HostClass = when {
        o[0] == LOOPBACK_FIRST -> HostClass.LOOPBACK
        o[0] == TEN -> HostClass.PRIVATE
        o[0] == ONE_SEVENTY_TWO && o[1] in SIXTEEN_TO_31 -> HostClass.PRIVATE
        o[0] == ONE_NINETY_TWO && o[1] == ONE_SIXTY_EIGHT -> HostClass.PRIVATE
        o[0] == ONE_SIXTY_NINE && o[1] == TWO_FIFTY_FOUR -> HostClass.PRIVATE
        o[0] == HUNDRED && o[1] in CGNAT_SECOND -> HostClass.PRIVATE
        else -> HostClass.NEEDS_CONSENT
    }

    private fun ofIpv6(b: List<Int>): HostClass {
        val mapped = (0 until MAPPED_PREFIX_ZEROS).all { b[it] == 0 } && b[MAPPED_PREFIX_ZEROS] == BYTE_MASK && b[MAPPED_PREFIX_ZEROS + 1] == BYTE_MASK
        if (mapped) return ofIpv4(b.subList(IPV6_BYTES - IPV4_PARTS, IPV6_BYTES))
        if ((0 until IPV6_BYTES - 1).all { b[it] == 0 } && b[IPV6_BYTES - 1] == 1) return HostClass.LOOPBACK
        if (b[0] and ULA_MASK == ULA_PREFIX) return HostClass.PRIVATE
        if (b[0] == LINK_LOCAL_FIRST && b[1] and LINK_LOCAL_MASK == LINK_LOCAL_SECOND) return HostClass.PRIVATE
        return HostClass.NEEDS_CONSENT
    }

    private const val LOCALHOST = "localhost"
    private const val MAX_NAME = 253
    private const val MAX_LABEL = 63
    private const val ASCII_END = 128
    private const val IPV4_PARTS = 4
    private const val IPV6_GROUPS = 8
    private const val IPV6_BYTES = 16
    private const val MAX_OCTET = 255
    private const val MAX_OCTET_DIGITS = 3
    private const val MAX_HEX_DIGITS = 4
    private const val HEX = 16
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFF
    private const val LOOPBACK_FIRST = 127
    private const val TEN = 10
    private const val ONE_SEVENTY_TWO = 172
    private val SIXTEEN_TO_31 = 16..31
    private const val ONE_NINETY_TWO = 192
    private const val ONE_SIXTY_EIGHT = 168
    private const val ONE_SIXTY_NINE = 169
    private const val TWO_FIFTY_FOUR = 254
    private const val HUNDRED = 100
    /** 100.64.0.0/10: the second octet 64..127. */
    private val CGNAT_SECOND = 64..127
    private const val MAPPED_PREFIX_ZEROS = 10
    private const val ULA_MASK = 0xFE
    private const val ULA_PREFIX = 0xFC
    private const val LINK_LOCAL_FIRST = 0xFE
    private const val LINK_LOCAL_MASK = 0xC0
    private const val LINK_LOCAL_SECOND = 0x80
}
