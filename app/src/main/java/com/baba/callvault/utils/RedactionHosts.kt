/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.RedactionChars.charAt
import com.baba.callvault.utils.RedactionChars.charBefore
import com.baba.callvault.utils.RedactionChars.hasAt
import com.baba.callvault.utils.RedactionChars.isAsciiAlnum
import com.baba.callvault.utils.RedactionChars.isHex

/**
 * The network rules of [Redaction] step 4 (design §3.8; security H3, R2-7, R4-2, R5-1): MAC and BSSID, LAN host names by
 * shape and by key, and the device serial in a Wireless-debugging mDNS service name. Hand-loop scanners, O(n).
 */
internal object RedactionHosts {

    const val MAC_PLACEHOLDER = "[mac]"
    const val HOST_PLACEHOLDER = "[host]"
    private const val SERIAL_PLACEHOLDER = "adb-[id]"

    private const val MAC_LENGTH = 17
    private const val MAC_GROUPS = 6

    /** Six two-hex-digit groups joined by one `:` or one `-` throughout, with no hex digit or joiner on either side. */
    fun macs(text: String): String {
        val edits = TextEdits(text)
        var i = 0
        while (i + MAC_LENGTH <= text.length) {
            val sep = text[i + 2]
            if ((sep == ':' || sep == '-') && isMacAt(text, i, sep)) {
                edits.replace(i, i + MAC_LENGTH, MAC_PLACEHOLDER)
                i += MAC_LENGTH
            } else {
                i++
            }
        }
        return edits.result()
    }

    private fun isMacAt(text: String, i: Int, sep: Char): Boolean {
        val before = charBefore(text, i)
        if (before != null && (isHex(before) || before == ':' || before == sep)) return false
        val after = charAt(text, i + MAC_LENGTH)
        if (after != null && (isHex(after) || after == ':' || after == sep)) return false
        for (g in 0 until MAC_GROUPS) {
            val at = i + g * 3
            if (!isHex(text[at]) || !isHex(text[at + 1])) return false
            if (g < MAC_GROUPS - 1 && text[at + 2] != sep) return false
        }
        return true
    }

    /** Longest first, so `.home.arpa` is tried before `.home`. */
    private val SUFFIXES = listOf(".localdomain", ".home.arpa", ".fritz.box", ".internal", ".local", ".home", ".lan")
    private const val MAX_LABEL = 63

    /**
     * A LAN host name: one label of 1-63 letters (any script), digits, `-` or `_`, then a LAN suffix, with no dotted
     * continuation after it → [HOST_PLACEHOLDER]. The label must start a name: the character before it is not a letter,
     * digit, `.`, `_` or `-` (security R5-1), so `com.android.internal.os.ZygoteInit` is never touched, while
     * `http://Kfir.local:5555`, `user@Kfir.local`, `ip:Kfir.local` and `a,Kfir.local` are.
     */
    fun hostNames(text: String): String {
        val edits = TextEdits(text)
        var dot = text.indexOf('.')
        while (dot >= 0) {
            val suffix = SUFFIXES.firstOrNull { hasAt(text, dot, it, ignoreCase = true) && endsName(text, dot + it.length) }
            val start = suffix?.let { labelStart(text, dot) }
            if (suffix != null && start != null && start >= edits.end) {
                edits.replace(start, dot + suffix.length, HOST_PLACEHOLDER)
                dot = text.indexOf('.', dot + suffix.length)
            } else {
                dot = text.indexOf('.', dot + 1)
            }
        }
        return edits.result()
    }

    /** After the suffix: the end, or not a letter, digit, `-` or `_`, and not `.` followed by a letter or digit. */
    private fun endsName(text: String, end: Int): Boolean {
        val after = charAt(text, end) ?: return true
        if (Character.isLetterOrDigit(after) || after == '-' || after == '_') return false
        return !(after == '.' && charAt(text, end + 1)?.let { Character.isLetterOrDigit(it) } == true)
    }

    /** Where the label ending at [dot] starts, or null when it is empty, too long, or the inside of a dotted name. */
    private fun labelStart(text: String, dot: Int): Int? {
        var i = dot
        while (i > 0 && dot - i <= MAX_LABEL) {
            val cp = Character.codePointBefore(text, i)
            if (!Character.isLetterOrDigit(cp) && cp != '-'.code && cp != '_'.code) break
            i -= Character.charCount(cp)
        }
        val length = dot - i
        if (length == 0 || length > MAX_LABEL) return null
        return if (charBefore(text, i) == '.') null else i
    }

    private val HOST_KEYS = listOf("dhcp_hostname=", "device_name=", "hostname=")
    private const val MAX_KEY = 32

    /** The value after `device_name=`, `hostname=` or `dhcp_hostname=` → [HOST_PLACEHOLDER], whatever its shape. */
    fun hostValuesByKey(text: String): String {
        if (!text.contains("name=", ignoreCase = true)) return text // every key ends so; one pass for most lines
        val edits = TextEdits(text)
        var i = 0
        while (i < text.length) {
            val key = if (charBefore(text, i)?.let { isAsciiAlnum(it) || it == '_' } == true) null
            else HOST_KEYS.firstOrNull { hasAt(text, i, it, ignoreCase = true) }
            if (key == null) { i++; continue }
            val from = i + key.length
            // Already the placeholder (a second pass): left as it is, so the rule is idempotent.
            val end = if (hasAt(text, from, HOST_PLACEHOLDER)) from else valueEnd(text, from)
            if (end > from) edits.replace(from, end, HOST_PLACEHOLDER)
            i = maxOf(end, from)
        }
        return edits.result()
    }

    /** A quoted value to its closing quote (or the end), else up to `,` `;` `)` `]`, the end, or a space before another `key=`. */
    private fun valueEnd(text: String, from: Int): Int {
        val first = charAt(text, from) ?: return from
        if (first == '"' || first == '\'') {
            val close = text.indexOf(first, from + 1)
            return if (close < 0) text.length else close + 1
        }
        var i = from
        while (i < text.length) {
            val c = text[i]
            if (c == ',' || c == ';' || c == ')' || c == ']') return i
            if (c == ' ' && startsKey(text, i + 1)) return i
            i++
        }
        return i
    }

    /** `key=` at [at]: a letter or `_`, then up to [MAX_KEY] letters, digits or `_`, then `=`. */
    private fun startsKey(text: String, at: Int): Boolean {
        val first = charAt(text, at) ?: return false
        if (!RedactionChars.isAsciiLetter(first) && first != '_') return false
        var i = at + 1
        while (i < text.length && i - at <= MAX_KEY && (isAsciiAlnum(text[i]) || text[i] == '_')) i++
        return charAt(text, i) == '='
    }

    /**
     * `adb-<serial>-<suffix>` (an mDNS service name for Wireless debugging, AdbMdns) → `adb-[id]`: the serial is the
     * device's. Not after a letter, digit, `_`, `-` or `.`, so the service types `_adb-tls-connect` and
     * `_adb-tls-pairing` stay; nor `adb-tls-…` written without its underscore.
     */
    fun mdnsSerials(text: String): String {
        val edits = TextEdits(text)
        var i = text.indexOf("adb-")
        while (i >= 0) {
            val before = charBefore(text, i)
            val starts = before == null || !(isAsciiAlnum(before) || before == '_' || before == '-' || before == '.')
            val serialEnd = alnumEnd(text, i + 4)
            val suffixEnd = if (serialEnd > i + 4 && charAt(text, serialEnd) == '-') alnumEnd(text, serialEnd + 1) else serialEnd
            val isServiceType = hasAt(text, i + 4, "tls-")
            if (starts && !isServiceType && suffixEnd > serialEnd + 1 && i >= edits.end) {
                edits.replace(i, suffixEnd, SERIAL_PLACEHOLDER)
                i = text.indexOf("adb-", suffixEnd)
            } else {
                i = text.indexOf("adb-", i + 4)
            }
        }
        return edits.result()
    }

    private fun alnumEnd(text: String, from: Int): Int {
        var i = from
        while (i < text.length && isAsciiAlnum(text[i])) i++
        return i
    }
}
