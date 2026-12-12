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
 * The storage-path rule of [Redaction] step 4 (design §3.8; security R2-6, R3-5, R4-3, R5-2). A folder or file name can
 * hold spaces, commas, apostrophes and brackets ("Sara Cohen", "Cohen, Sara", "Sara's Calls", "Calls (old)"), so a
 * storage path is redacted to the END OF THE LINE, or, when it starts right after an opener (`"` `'` `(` `[` `<`), to
 * that opener's matching closer: brackets count their nesting, and a quote closes only when a delimiter follows it, so
 * the apostrophe in "Sara's" does not. With no qualifying closer, to the end of the line. A trailing errno
 * (`: ENOENT`, `: open failed: EACCES (Permission denied)`) is kept after a path that ran to the end of the line.
 *
 * Our own app-private paths are protected earlier, by [RedactionSpans], and are the only exception.
 */
internal object RedactionPaths {

    const val PATH_PLACEHOLDER = "[path]"

    /** Roots that start a path wherever they appear: they begin with `/`. */
    private val SLASH_ROOTS = listOf(
        "/storage/", "/sdcard/", "/emulated/", "/mnt/media_rw/", "/mnt/user/", "/mnt/pass_through/", "/data/media/",
        "/data/user/", "/data/user_de/",
        // Round 2 (security R10). Our own /data/data/<app>/ paths are protected earlier by RedactionSpans.
        "/mnt/sdcard/", "/mnt/runtime/", "/mnt/expand/", "/data/data/",
    )

    /** A raw file URI: its path is not percent-encoded, so it holds the spaces of a name (security R2-6). */
    private const val FILE_SCHEME = "file://"

    /** Roots that need a word start before them (as does [FILE_SCHEME]). */
    private val WORD_ROOTS = listOf(
        "primary:", "Android/data/",
        // Relative recording folders other recorders and phones use (security R10); a name in them has no other root.
        "MIUI/", "Recordings/", "CallRecordings/", "Sounds/CallRecord", "Record/Call/",
    )

    private const val VOLUME_ID_LENGTH = 10 // XXXX-XXXX:

    private val OPENERS = mapOf('(' to ')', '[' to ']', '<' to '>')
    private val QUOTES = setOf('"', '\'')
    private val QUOTE_DELIMITERS = setOf(' ', '\t', ',', ':', ';', ')', ']', '>')

    fun paths(text: String): String {
        if (text.indexOf('/') < 0 && text.indexOf(':') < 0 && text.indexOf('%') < 0) return text // every root holds one
        val edits = TextEdits(text)
        var i = 0
        while (i < text.length) {
            if (!startsPath(text, i)) { i++; continue }
            val opener = charBefore(text, i)
            val end = when {
                opener != null && opener in OPENERS -> bracketClose(text, i, opener, OPENERS.getValue(opener))
                opener != null && opener in QUOTES -> quoteClose(text, i, opener)
                else -> -1
            }
            val spanEnd = if (end >= 0) end else errnoTailStart(text, i)
            edits.replace(i, spanEnd, PATH_PLACEHOLDER)
            i = if (end >= 0) end else text.length
        }
        return edits.result()
    }

    private fun startsPath(text: String, i: Int): Boolean {
        val c = text[i]
        if (c == '/') return SLASH_ROOTS.any { hasAt(text, i, it) }
        if (c != 'f' && c != 'p' && c != 'A' && c != 'M' && c != 'R' && c != 'C' && c != 'S' && !isHex(c)) return false
        if (charBefore(text, i)?.let { isAsciiAlnum(it) } == true) return false
        return hasAt(text, i, FILE_SCHEME) || WORD_ROOTS.any { hasAt(text, i, it) } || isVolumeId(text, i) ||
            hasAt(text, i, ENCODED_PRIMARY, ignoreCase = true) || isEncodedVolumeId(text, i)
    }

    /**
     * Security S4: a document id printed percent-encoded with no `content://` in front (`primary%3ACalls%2FSara`, from
     * `uri.encodedPath`); its `/` are `%2F`, so it runs to the end of the line like any root.
     */
    private const val ENCODED_PRIMARY = "primary%3A"

    /** `XXXX-XXXX%3A`, an SD card's volume id, percent-encoded. */
    private fun isEncodedVolumeId(text: String, i: Int): Boolean {
        val colonAt = i + VOLUME_ID_LENGTH - 1
        if (!hasAt(text, colonAt, "%3A", ignoreCase = true) || text[i + 4] != '-') return false
        for (k in 0 until 4) if (!isHex(text[i + k]) || !isHex(text[i + 5 + k])) return false
        return true
    }

    /** `XXXX-XXXX:`, an SD card's document-id volume. */
    private fun isVolumeId(text: String, i: Int): Boolean {
        if (i + VOLUME_ID_LENGTH > text.length || text[i + 4] != '-' || text[i + 9] != ':') return false
        for (k in 0 until 4) if (!isHex(text[i + k]) || !isHex(text[i + 5 + k])) return false
        return true
    }

    /** The index of the closer matching an [open] before [from], counting nesting; -1 when there is none. */
    private fun bracketClose(text: String, from: Int, open: Char, close: Char): Int {
        var depth = 1
        for (k in from until text.length) {
            when (text[k]) {
                open -> depth++
                close -> if (--depth == 0) return k
            }
        }
        return -1
    }

    /** The first [quote] after [from] followed by a delimiter or the end; -1 when there is none. */
    private fun quoteClose(text: String, from: Int, quote: Char): Int {
        var k = text.indexOf(quote, from)
        while (k >= 0) {
            val after = charAt(text, k + 1)
            if (after == null || after in QUOTE_DELIMITERS) return k
            k = text.indexOf(quote, k + 1)
        }
        return -1
    }

    private const val CONTENT_SCHEME = "content://"
    private val URI_STOPS = setOf('"', '\'', '<', '>', ')', ']')

    /**
     * Security R1 (G12-B0 r2): a `content://` URI keeps its scheme and authority, and everything after the authority
     * becomes [PATH_PLACEHOLDER] (`content://com.android.externalstorage.documents/[path]`). A SAF tree or document id
     * carries the folder and file names percent-encoded (`primary%3ACalls%2FSara%20Cohen`), which no path root or name
     * rule can see; the authority still says which provider (local storage, Drive, downloads) a problem is about. The
     * authority is kept whole by design: a SAF or Drive authority is a provider's package-style name, never a user or a
     * host (a `user@host` authority does not occur in the URIs we log; Kotlin review r2 L3).
     */
    fun contentUris(text: String): String {
        var i = text.indexOf(CONTENT_SCHEME)
        if (i < 0) return text
        val edits = TextEdits(text)
        while (i >= 0) {
            val authorityStart = i + CONTENT_SCHEME.length
            var slash = authorityStart
            while (slash < text.length && text[slash] != '/' && !text[slash].isWhitespace() && text[slash] !in URI_STOPS) slash++
            var end = slash
            if (charAt(text, slash) == '/') {
                end = slash + 1
                while (end < text.length && !text[end].isWhitespace() && text[end] !in URI_STOPS) end++
            }
            val done = hasAt(text, slash + 1, PATH_PLACEHOLDER) // a second pass: the URI is already cut
            val isWordStart = charBefore(text, i)?.let { isAsciiAlnum(it) } != true
            if (isWordStart && !done && end > slash + 1 && slash + 1 >= edits.end) edits.replace(slash + 1, end, PATH_PLACEHOLDER)
            i = text.indexOf(CONTENT_SCHEME, maxOf(end, i + 1))
        }
        return edits.result()
    }

    private const val MAX_ERRNO = 15
    private const val MAX_ERRNO_TEXT = 60
    private const val OPEN_FAILED = ": open failed"

    /**
     * Where a trailing `: EXXX` errno (optionally `: open failed` before it and ` (message)` after it) starts, so it is
     * kept; the end of the line when there is none. The errno is upper case letters only; the message letters and spaces.
     */
    private fun errnoTailStart(text: String, from: Int): Int {
        val colon = text.lastIndexOf(": E")
        if (colon < from) return text.length
        var i = colon + 3
        val errnoStart = colon + 2
        while (i < text.length && text[i] in 'A'..'Z') i++
        if (i - errnoStart !in 2..MAX_ERRNO) return text.length
        if (i < text.length && !messageTail(text, i)) return text.length
        val start = if (colon - OPEN_FAILED.length >= from && hasAt(text, colon - OPEN_FAILED.length, OPEN_FAILED)) colon - OPEN_FAILED.length else colon
        return start
    }

    /** ` (No such file or directory)` to the end of the line. */
    private fun messageTail(text: String, at: Int): Boolean {
        if (!hasAt(text, at, " (") || text.last() != ')') return false
        val body = text.length - 1 - (at + 2)
        if (body !in 1..MAX_ERRNO_TEXT) return false
        for (k in at + 2 until text.length - 1) if (!(text[k].isLetter() || text[k] == ' ')) return false
        return true
    }
}
