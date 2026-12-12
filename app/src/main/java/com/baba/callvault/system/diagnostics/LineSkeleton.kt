/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

/** What turns a message into its skeleton; an interface so a test can make it fail. */
fun interface LineShaper {
    fun of(tag: String, message: String): String
}

/**
 * Layer 2 of the report's system sections (G12-B, design W3-G12 §3.9, review R2-H1, security R3-4): a system line that no
 * template knows keeps its SHAPE, its framework words and its trusted numbers, and loses every other word.
 *
 * `BluetoothHeadset: John's AirPods connected, profile A2DP` → `<word> <word> connected, profile A2DP`. The rules, in order,
 * on a message already passed through the export redactor (so an e-mail, a number or a path is gone before its punctuation
 * is kept):
 * - a placeholder the redactor wrote (`[path]`, `[mac]`, `<ip:private>`, `[C:…]`, exactly those) is kept as it is;
 * - a quoted string (`"…"` or `'…'` at a word start) is one `<word>`;
 * - a run of letters, digits, `_` and an inner `'` is one token, so a number is never split from its name (`AirPods3`);
 *   - only digits: kept after a trusted measurement key (`pid=`, `ms=`, `size:` …) and at most 9 digits, else `<num>`;
 *   - a hex run (`0x…`, or hex letters and digits mixed, 4 or more) → `<hex>`;
 *   - any token with a non-ASCII character (any script, a mark, an enclosed or fullwidth form, a math letter) → `<word>`;
 *   - a word in the [vocabulary], matched case-sensitively, is kept; any other word → `<word>`;
 * - a package name (`a.b.c`) → `<pkg>`, unless it is ours, `android`, `com.android.shell` or a known calling app;
 * - a sign and 1-4 digits standing alone → `<code:-38>`; in a telephony, contacts or SMS tag → `<num>`;
 * - punctuation is kept; a run of spaces is one space.
 */
class LineSkeleton(private val vocabulary: Set<String>, private val keptPackages: Set<String>) : LineShaper {

    /** The skeleton of [message] (already redacted) for a line of [tag]. Throws only on a bug; the caller fails closed. */
    override fun of(tag: String, message: String): String {
        val phoneTag = isPhoneTag(tag)
        val out = StringBuilder(message.length)
        val prior = ArrayList<String>() // the original tokens seen, to find the key before a number
        var i = 0
        while (i < message.length) {
            val c = message[i]
            when {
                c.isWhitespace() -> {
                    while (i < message.length && message[i].isWhitespace()) i++
                    if (out.isNotEmpty()) out.append(' ')
                    prior += " "
                }
                c == '[' && placeholderEnd(message, i, '[', ']') > 0 -> {
                    val end = placeholderEnd(message, i, '[', ']')
                    out.append(message, i, end); prior += message.substring(i, end); i = end
                }
                c == '<' && placeholderEnd(message, i, '<', '>') > 0 -> {
                    val end = placeholderEnd(message, i, '<', '>')
                    out.append(message, i, end); prior += message.substring(i, end); i = end
                }
                (c == '"' || c == '\'') && atWordStart(message, i) -> {
                    val close = message.indexOf(c, i + 1)
                    val end = if (close < 0) message.length else close + 1
                    out.append(WORD); prior += WORD; i = end
                }
                (c == '-' || c == '+') && isSignedCode(message, i) -> {
                    var end = i + 1
                    while (end < message.length && message[end].isAsciiDigit()) end++
                    out.append(if (phoneTag) NUM else "<code:${message.substring(i, end)}>")
                    prior += message.substring(i, end); i = end
                }
                isTokenChar(c) -> {
                    val end = tokenEnd(message, i)
                    val token = message.substring(i, end)
                    out.append(render(token, prior))
                    prior += token; i = end
                }
                else -> { out.append(c); prior += c.toString(); i++ }
            }
        }
        return out.toString().trimEnd()
    }

    /** A token, or a dotted name made of tokens. */
    private fun render(token: String, prior: List<String>): String = when {
        token.contains('.') -> renderDotted(token)
        token.all { it.isAsciiDigit() } -> if (token.length <= MAX_KEPT_DIGITS && afterMeasurementKey(prior)) token else NUM
        isHex(token) -> HEX
        // Only a pure-ASCII token is looked up: any other letter, mark, symbol or compatibility form is a word of its own.
        !isAscii(token) -> WORD
        token in vocabulary -> token
        else -> WORD
    }

    /** `com.example.app` → `<pkg>` unless kept; `16.0.9` (a version) → each part as a number; `a.b` mixed → each part. */
    private fun renderDotted(token: String): String {
        val parts = token.split('.')
        if (parts.any { it.isEmpty() }) return parts.joinToString(".") { if (it.isEmpty()) "" else render(it, emptyList()) }
        if (parts.size >= 2 && parts.first().first().isLetter() && parts.all { p -> p.all { it.isLetterOrDigit() || it == '_' } } &&
            isAscii(token)
        ) {
            return if (token in keptPackages) token else PKG
        }
        return parts.joinToString(".") { render(it, emptyList()) }
    }

    private fun afterMeasurementKey(prior: List<String>): Boolean {
        // The tokens before the number: optional space, `=` or `:`, optional space, then the key itself.
        var k = prior.size - 1
        if (k >= 0 && prior[k] == " ") k--
        if (k < 0 || (prior[k] != "=" && prior[k] != ":")) return false
        k--
        if (k >= 0 && prior[k] == " ") k--
        return k >= 0 && isMeasurementKey(prior[k])
    }

    companion object {
        const val WORD = "<word>"
        const val NUM = "<num>"
        const val HEX = "<hex>"
        const val PKG = "<pkg>"
        const val WITHHELD = "[message withheld: skeleton error]"

        /** A kept number has at most this many digits: a phone number has more. */
        const val MAX_KEPT_DIGITS = 9

        /** The redactor's placeholders are short and made of these characters. */
        private const val MAX_PLACEHOLDER = 48

        /** The keys a number may follow and be kept (LogRedaction's MEASUREMENT_KEYS, the same list and matching). */
        private val MEASUREMENT = listOf(
            "ms", "millis", "bytes", "size", "elapsed", "pid", "uid", "version", "length", "duration", "delay", "timeout",
            "count", "frames", "samples",
        )

        fun isMeasurementKey(key: String): Boolean {
            val lower = key.lowercase()
            return MEASUREMENT.any { m ->
                lower == m || (key.endsWith(m.replaceFirstChar { it.uppercase() }) && key.length > m.length && key[key.length - m.length - 1].let { it.isLowerCase() || it.isDigit() }) ||
                    lower.endsWith("_$m")
            }
        }

        /** Telephony, contacts and SMS tags: no number is kept there, not even a small code. */
        fun isPhoneTag(tag: String): Boolean {
            val t = tag.lowercase()
            return PHONE_TAG_WORDS.any { t.contains(it) }
        }

        private val PHONE_TAG_WORDS = listOf("telephony", "telecom", "phone", "ril", "sms", "mms", "contact", "call", "imsservice", "carrier", "dialer", "callerid")

        private fun Char.isAsciiDigit() = this in '0'..'9'

        /**
         * Round 2 (security M1): ASCII letters, digits and `_`, and EVERY non-ASCII character that is not a space: letters
         * of any script, marks (Mn, Mc), symbols such as enclosed letters (So), and both halves of a surrogate pair. A
         * supplementary code point (`𝓙`) is therefore never split, the loop walks whole code points, and a token holding
         * any of them is `<word>`. Only ASCII punctuation and spaces are copied as they are.
         */
        private fun isTokenChar(c: Char) =
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || (c.code >= ASCII_END && !c.isWhitespace())

        private const val ASCII_END = 128

        private fun isAscii(s: String) = s.all { it.code < ASCII_END }

        /** Letters, digits, `_`, an inner `'` (John's) and inner dots (a package or a version), as one token. */
        private fun tokenEnd(s: String, from: Int): Int {
            var i = from
            while (i < s.length) {
                val c = s[i]
                val inner = (c == '\'' || c == '.') && i + 1 < s.length && isTokenChar(s[i + 1]) && i > from
                if (isTokenChar(c) || inner) i++ else break
            }
            return i
        }

        private fun atWordStart(s: String, i: Int) = i == 0 || !isTokenChar(s[i - 1])

        private fun isSignedCode(s: String, i: Int): Boolean {
            if (i > 0 && (isTokenChar(s[i - 1]) || s[i - 1] == '.')) return false
            var end = i + 1
            while (end < s.length && s[end].isAsciiDigit()) end++
            val digits = end - i - 1
            if (digits !in 1..4) return false
            return end == s.length || !(isTokenChar(s[end]) || s[end] == '.')
        }

        /** After a placeholder the redactor or this class wrote, starting at [i]; -1 when there is none. */
        private fun placeholderEnd(s: String, i: Int, open: Char, close: Char): Int {
            // Bounded (review L1): a placeholder is short, so the closer is looked for only within MAX_PLACEHOLDER.
            var end = -1
            val limit = minOf(s.length, i + MAX_PLACEHOLDER + 1)
            for (k in i + 1 until limit) if (s[k] == close) { end = k; break }
            if (end < 0) return -1
            val body = s.substring(i + 1, end)
            val ok = if (open == '[') body in BRACKET_PLACEHOLDERS || CONTACT_TOKEN.matches(body)
            else body in ANGLE_PLACEHOLDERS || CODE_TOKEN.matches(body)
            return if (ok) end + 1 else -1
        }

        /** Exactly the redactor's own `[...]` tokens (Redaction*, LogRedaction) and the report's `[tag]`. */
        private val BRACKET_PLACEHOLDERS = setOf(
            "path", "mac", "host", "id", "name", "URI", "PHONE_REDACTED", "EMAIL_REDACTED", "KEY_REDACTED", "tag", "other",
        )

        /** A contact's pseudonym, `[C:` and 4 hex (LogRedaction). */
        private val CONTACT_TOKEN = Regex("""C:[0-9a-f]{4}""")

        /** The redactor's `<ip:…>` and `<key>`, and this class's own placeholders. */
        private val ANGLE_PLACEHOLDERS = setOf(
            "ip:private", "ip:public", "ip:linklocal", "ip:cgnat", "ip:loopback", "key", "word", "num", "hex", "pkg",
        )

        private val CODE_TOKEN = Regex("""code:[+-]\d{1,4}""")

        private fun isHex(t: String): Boolean {
            if ((t.startsWith("0x") || t.startsWith("0X")) && t.length > 2 && t.substring(2).all { it.isHexDigit() }) return true
            return t.length >= 4 && t.all { it.isHexDigit() } && t.any { it.isAsciiDigit() } && t.any { it.isLetter() }
        }

        private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    }
}
