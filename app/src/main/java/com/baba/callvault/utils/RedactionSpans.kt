/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.RedactionChars.charAt
import com.baba.callvault.utils.RedactionChars.charBefore
import com.baba.callvault.utils.RedactionChars.hasAt
import com.baba.callvault.utils.RedactionChars.isAsciiDigit
import com.baba.callvault.utils.RedactionChars.isHex
import com.baba.callvault.utils.RedactionChars.isLowerHex
import com.baba.callvault.utils.RedactionChars.isWordChar

/**
 * Step 3 of [Redaction] (design §3.8; security R3-3, R4-1, R4-5, R5-3; brief corrections 1 and 2): our own diagnostic
 * values, found by one hand-loop pass and replaced by a private-use placeholder that no rule can match, then put back
 * after the rules. Each has a fixed width and boundaries, so the text around it can neither forge nor break it:
 *
 * - at the start of a line, a logcat header (`MM-dd HH:mm:ss.SSS pid tid L `) or our stamp (`yyyy-MM-dd HH:mm:ss.SSS`),
 *   with real dates and times;
 * - `k:` + exactly 16 lowercase hex with at least one a-f letter ([SaltedKey]);
 * - `[C:` + exactly 4 lowercase hex + `]` (a contact token): protected from the new rules only, and put back before
 *   [LogRedaction] runs, which knows its own tokens;
 * - `stamp=` + exactly 17 ASCII digits (yyyyMMddHHmmssSSS, a real date in 2020-2100) + `.` + a known audio extension,
 *   then the end or a delimiter. Anything else after the digits (`_Sara.ogg`, no extension) is not protected;
 * - our app-private path, `/data/data/<app>/`, `/data/user/<n>/<app>/` or `/data/user_de/<n>/<app>/` followed by a
 *   directory from a closed list; what follows it still goes through every rule;
 * - the 40-hex value after `BuildId:`, `build_id=` or `fingerprint=`.
 *
 * The left boundary of a token is the start or a character that is not a letter, digit or `:`; the right one the end or
 * a character that is not a letter or digit. The input never holds a private-use character: [RedactionNormaliser]
 * strips them first, and restore bounds-checks every index.
 */
internal class RedactionSpans {

    private val spans = ArrayList<String>()
    private val isContact = ArrayList<Boolean>()

    fun protect(text: String): String {
        val edits = TextEdits(text)
        val header = headerEnd(text)
        if (header > 0) edits.replace(0, header, placeholder(text.substring(0, header), contact = false) ?: return text)
        var i = header
        while (i < text.length) {
            val end = spanEnd(text, i)
            if (end > i) {
                val ph = placeholder(text.substring(i, end), contact = text[i] == '[') ?: break
                edits.replace(i, end, ph)
                i = end
            } else {
                i++
            }
        }
        return edits.result()
    }

    /** Puts the contact tokens back, so [LogRedaction] sees them as its own. */
    fun restoreContactTokens(text: String): String = restore(text, contactOnly = true)

    fun restoreAll(text: String): String = restore(text, contactOnly = false)

    private fun restore(text: String, contactOnly: Boolean): String {
        if (spans.isEmpty()) return text
        val out = StringBuilder(text.length + 32)
        for (c in text) {
            val index = c.code - PLACEHOLDER_BASE
            when {
                index !in 0 until MAX_SPANS -> out.append(c)
                index >= spans.size -> Unit // never produced by protect(): dropped, not printed
                contactOnly && !isContact[index] -> out.append(c)
                else -> out.append(spans[index])
            }
        }
        return out.toString()
    }

    private fun placeholder(span: String, contact: Boolean): String? {
        if (spans.size >= MAX_SPANS) return null
        spans += span
        isContact += contact
        return (PLACEHOLDER_BASE + spans.size - 1).toChar().toString()
    }

    /** The end of a protected token starting at [i], or [i] when none starts there. */
    private fun spanEnd(text: String, i: Int): Int {
        val buildId = buildIdValueEnd(text, i)
        if (buildId > i) return buildId
        val c = text[i]
        if (c == '/') return appPathEnd(text, i)
        if (!leftBoundary(text, i)) return i
        return when (c) {
            'k' -> saltedKeyEnd(text, i)
            '[' -> contactTokenEnd(text, i)
            's' -> stampEnd(text, i)
            'u' -> uidEnd(text, i)
            else -> i
        }
    }

    private fun leftBoundary(text: String, i: Int): Boolean {
        val before = charBefore(text, i) ?: return true
        return !isWordChar(before) && before != ':'
    }

    private fun rightBoundary(text: String, i: Int): Boolean {
        val after = charAt(text, i) ?: return true
        return !isWordChar(after)
    }

    private fun saltedKeyEnd(text: String, i: Int): Int {
        if (!hasAt(text, i, "k:")) return i
        val end = i + 2 + SaltedKey.HEX_CHARS
        if (end > text.length || !rightBoundary(text, end)) return i
        var letter = false
        for (k in i + 2 until end) {
            val h = text[k]
            if (!isLowerHex(h)) return i
            if (h in 'a'..'f') letter = true
        }
        return if (letter) end else i
    }

    /**
     * An Android app uid as `ps` prints it (`u0_a311`, `u10_a1311`, `u0_i9000`, `u0_s1000`): kept whole, so the rules
     * never read its digits plus the pid after it as one phone number (OP9 run 2026-12-04, BabApps #518).
     */
    private fun uidEnd(text: String, i: Int): Int {
        val userEnd = RedactionChars.digitsEnd(text, i + 1)
        if (userEnd == i + 1 || userEnd - (i + 1) > MAX_USER_DIGITS || !hasAt(text, userEnd, "_")) return i
        val kind = charAt(text, userEnd + 1)
        if (kind != 'a' && kind != 'i' && kind != 's') return i
        val end = RedactionChars.digitsEnd(text, userEnd + 2)
        if (end == userEnd + 2 || end - (userEnd + 2) > MAX_UID_DIGITS) return i
        return if (rightBoundary(text, end)) end else i
    }

    private fun contactTokenEnd(text: String, i: Int): Int {
        if (!hasAt(text, i, "[C:")) return i
        val close = i + 3 + LogRedaction.TOKEN_HEX_DIGITS
        if (close >= text.length || text[close] != ']') return i
        for (k in i + 3 until close) if (!isLowerHex(text[k])) return i
        return if (rightBoundary(text, close + 1)) close + 1 else i
    }

    private fun stampEnd(text: String, i: Int): Int {
        if (!hasAt(text, i, STAMP_KEY)) return i
        val digits = i + STAMP_KEY.length
        val dot = digits + STAMP_DIGITS
        if (dot >= text.length || text[dot] != '.') return i
        for (k in digits until dot) if (!isAsciiDigit(text[k])) return i
        if (!RecordingStamp.isValid(text, digits)) return i
        val ext = STAMP_EXTENSIONS.firstOrNull { hasAt(text, dot + 1, it, ignoreCase = true) } ?: return i
        val end = dot + 1 + ext.length
        val after = charAt(text, end) ?: return end
        return if (after.isWhitespace() || after in STAMP_DELIMITERS) end else i
    }

    private fun appPathEnd(text: String, i: Int): Int {
        val owner = APP_ROOTS.firstNotNullOfOrNull { root -> afterAppRoot(text, i, root) } ?: return i
        val dir = APP_DIRS.firstOrNull { hasAt(text, owner, it) } ?: return i
        val end = owner + dir.length
        val after = charAt(text, end) ?: return end
        return when {
            after == '/' -> end + 1
            isWordChar(after) || after == '_' || after == '.' || after == '-' -> i
            else -> end
        }
    }

    /** After `/data/data/<app>/`, `/data/user/<n>/<app>/` or `/data/user_de/<n>/<app>/` at [i], or null. */
    private fun afterAppRoot(text: String, i: Int, root: String): Int? {
        if (!hasAt(text, i, root)) return null
        var at = i + root.length
        if (root != DATA_DATA) {
            val usersEnd = RedactionChars.digitsEnd(text, at)
            if (usersEnd == at || usersEnd - at > MAX_USER_DIGITS || charAt(text, usersEnd) != '/') return null
            at = usersEnd + 1
        }
        return if (hasAt(text, at, APP_DIR)) at + APP_DIR.length else null
    }

    /** A 40-hex build id right after `BuildId:`, `BuildId: `, `build_id=` or `fingerprint=`: the value is the span. */
    private fun buildIdValueEnd(text: String, i: Int): Int {
        if (!isHex(text[i]) || (i > 0 && isHex(text[i - 1]))) return i
        val keyEnd = if (charBefore(text, i) == ' ') i - 1 else i
        if (BUILD_ID_KEYS.none { hasAt(text, keyEnd - it.length, it) }) return i
        val end = i + BUILD_ID_HEX
        if (end > text.length || !rightBoundary(text, end)) return i
        for (k in i until end) if (!isHex(text[k])) return i
        return end
    }

    companion object {
        private const val PLACEHOLDER_BASE = 0xE000
        private const val MAX_SPANS = 0x1900
        private const val STAMP_KEY = "stamp="
        const val STAMP_DIGITS = 17
        private const val MAX_USER_DIGITS = 4
        private const val MAX_UID_DIGITS = 6
        private const val BUILD_ID_HEX = 40
        private const val DATA_DATA = "/data/data/"

        /**
         * The brief's closed list (correction 1), matched case-insensitively; round 2 (security R3) adds the staging and
         * partial suffixes (`.tmp`, `.part`) and the imported formats (`.oga`, `.mp4`), with the same strict digits.
         */
        val STAMP_EXTENSIONS = listOf("ogg", "m4a", "opus", "mp3", "wav", "aac", "amr", "oga", "mp4", "tmp", "part")

        private val STAMP_DELIMITERS = setOf(',', ';', ')', ']', '>', '"', '\'')
        private val APP_ROOTS = listOf(DATA_DATA, "/data/user/", "/data/user_de/")
        private val APP_DIRS = listOf(
            "files", "cache", "no_backup", "databases", "shared_prefs", "models", "repair", "crash_traces", "logs", "exports",
        )
        private val BUILD_ID_KEYS = listOf("BuildId:", "build_id=", "fingerprint=")

        /** Built once: [afterAppRoot] runs at every `/data/` (Kotlin review L4). */
        private val APP_DIR = BuildConfig.APPLICATION_ID + "/"

        private const val MAX_INDENT = 8

        /**
         * The end of a line-start header: a logcat header or our own stamp, after at most [MAX_INDENT] spaces or tabs (the
         * report indents the logcat lines it quotes; found by the round-2 replay); 0 when the line has neither.
         */
        fun headerEnd(text: String): Int {
            var indent = 0
            while (indent < text.length && indent < MAX_INDENT && (text[indent] == ' ' || text[indent] == '\t')) indent++
            val rest = if (indent == 0) text else text.substring(indent)
            val end = maxOf(LogcatHeader.end(rest), RecordingStamp.ourStampEnd(rest))
            return if (end == 0) 0 else indent + end
        }
    }
}
