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
import com.baba.callvault.utils.RedactionChars.isAsciiDigit
import com.baba.callvault.utils.RedactionChars.isAsciiLetter
import com.baba.callvault.utils.RedactionChars.isHex

/**
 * The digit rules of [Redaction] step 4 (design §3.8; security H2, R2-2, R2-8, R3-2): hand-loop scanners, one pass each,
 * with a look-back of a few characters, so O(n) by construction.
 */
internal object RedactionDigits {

    const val ID_PLACEHOLDER = "[id]"
    const val PHONE_PLACEHOLDER = "[PHONE_REDACTED]"
    const val URI_PLACEHOLDER = "[URI]"

    /** ICCID, IMSI with prefix, card numbers, long serials: 16 or more digits. */
    private const val LONG_RUN_DIGITS = 16

    /** 16 or more hex characters (Android ID, a 32-hex id, an unhyphenated UUID). */
    private const val LONG_HEX_CHARS = 16

    /**
     * A run of [LONG_RUN_DIGITS] or more digits, unbroken or joined only by single spaces or single dashes (never `_`,
     * `.`, `,` or `/`, so pid and uid lists with commas and our dotted versions are never joined) → [ID_PLACEHOLDER].
     * An unbroken run right after a measurement key or before a unit we emit is kept, as the phone rule keeps it.
     */
    fun longDigitRuns(text: String): String {
        val edits = TextEdits(text)
        var i = 0
        while (i < text.length) {
            if (!isAsciiDigit(text[i]) || (i > 0 && isAsciiDigit(text[i - 1]))) { i++; continue }
            var end = RedactionChars.digitsEnd(text, i)
            var digits = end - i
            var joined = false
            while (end + 1 < text.length && text[end] in RUN_JOINERS && isAsciiDigit(text[end + 1])) {
                val next = RedactionChars.digitsEnd(text, end + 1)
                digits += next - end - 1
                end = next
                joined = true
            }
            // The length first: the exemption checks allocate, and most runs are short (Kotlin review L4).
            val kept = digits < LONG_RUN_DIGITS || (!joined && (Measurement.keyBefore(text, i) || Measurement.unitAfter(text, end)))
            if (!kept) edits.replace(i, end, ID_PLACEHOLDER)
            i = end
        }
        return edits.result()
    }

    /** A run of [LONG_HEX_CHARS] or more hex characters holding at least one letter → [ID_PLACEHOLDER] (all digits: the rule above). */
    fun longHexRuns(text: String): String {
        val edits = TextEdits(text)
        var i = 0
        while (i < text.length) {
            if (!isHex(text[i])) { i++; continue }
            var end = i
            var letter = false
            while (end < text.length && isHex(text[end])) {
                if (!isAsciiDigit(text[end])) letter = true
                end++
            }
            if (end - i >= LONG_HEX_CHARS && letter) edits.replace(i, end, ID_PLACEHOLDER)
            i = end
        }
        return edits.result()
    }

    private const val STAMP_KEY = "stamp="
    private val NAME_ENDINGS = (LogRedaction.NAME_EXTENSIONS + listOf("md", "json")).map { ".$it" }

    /**
     * A `stamp=` that [RedactionSpans] did not protect (invalid digits, a sign, a name after the digits, no or another
     * extension): its value goes, up to and including the first recording extension on the line, else to the next space
     * (security R4-1). The name rule cannot see a name after it, since it needs a real date in front.
     */
    fun unprotectedStamps(text: String): String {
        if (!text.contains(STAMP_KEY)) return text
        val edits = TextEdits(text)
        var i = text.indexOf(STAMP_KEY)
        while (i >= 0) {
            val from = i + STAMP_KEY.length
            // Security R7: `timestamp=` or `start_stamp=` is another key, not ours (the same left boundary as the span).
            val before = charBefore(text, i)
            val isOurKey = before == null || !(Character.isLetterOrDigit(before) || before == '_' || before == ':')
            val end = if (!isOurKey || hasAt(text, from, ID_PLACEHOLDER)) from else stampValueEnd(text, from)
            if (end > from && from >= edits.end) edits.replace(from, end, ID_PLACEHOLDER)
            i = text.indexOf(STAMP_KEY, maxOf(end, from))
        }
        return edits.result()
    }

    private fun stampValueEnd(text: String, from: Int): Int {
        var firstSpace = -1
        var i = from
        while (i < text.length) {
            if (text[i] == '.') NAME_ENDINGS.firstOrNull { hasAt(text, i, it, ignoreCase = true) }?.let { return i + it.length }
            if (firstSpace < 0 && text[i].isWhitespace()) firstSpace = i
            i++
        }
        return if (firstSpace >= 0) firstSpace else text.length
    }

    private val URI_SCHEMES = listOf("smsto:", "mmsto:", "tel:", "sms:", "mms:")

    /** `tel:`, `sms:`, `smsto:`, `mms:`, `mmsto:` URIs, any case, as a whole → [URI_PLACEHOLDER]. */
    fun phoneUris(text: String): String {
        val edits = TextEdits(text)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if ((c != 't' && c != 'T' && c != 's' && c != 'S' && c != 'm' && c != 'M') || isLetterOrDigitBefore(text, i)) { i++; continue }
            val scheme = URI_SCHEMES.firstOrNull { hasAt(text, i, it, ignoreCase = true) }
            if (scheme == null) { i++; continue }
            var end = i + scheme.length
            while (end < text.length && !text[end].isWhitespace() && text[end] !in URI_STOPS) end++
            if (end > i + scheme.length) {
                edits.replace(i, end, URI_PLACEHOLDER)
                i = end
            } else {
                i += scheme.length
            }
        }
        return edits.result()
    }

    private val URI_STOPS = setOf('"', '\'', '<', '>', ')', ']')

    private val PHONE_WORDS = listOf("number", "caller", "phone", "tel", "ext")
    private const val SHORT_MIN = 4
    private const val SHORT_MAX = 6
    private const val MAX_JOINERS = 3
    private val JOINERS = setOf(' ', '\t', ':', '=', '#', '.', '-')

    /** What joins the digit groups of a long id: a single space, tab or dash (security R6: a tab too). */
    private val RUN_JOINERS = setOf(' ', '\t', '-')

    /**
     * A 4-6 digit run right after `tel`, `phone`, `number`, `caller` or `ext` (any case, a whole word, up to three of
     * ` :=#.-` between) → [PHONE_PLACEHOLDER]. Shorter numbers otherwise stay: they are pids, ports and counts.
     */
    fun shortNumbersAfterPhoneWords(text: String): String {
        if (text.none { isAsciiDigit(it) }) return text
        val edits = TextEdits(text)
        var i = 0
        while (i < text.length) {
            if (!isAsciiLetter(text[i]) || isLetterOrDigitBefore(text, i)) { i++; continue }
            val word = PHONE_WORDS.firstOrNull { hasAt(text, i, it, ignoreCase = true) }
            val afterWord = word?.let { i + it.length }
            if (afterWord == null || charAt(text, afterWord)?.let { isAsciiAlnum(it) || it == '_' } == true) { i++; continue }
            var at = afterWord
            while (at < text.length && text[at] in JOINERS && at - afterWord < MAX_JOINERS) at++
            val end = RedactionChars.digitsEnd(text, at)
            if (end - at in SHORT_MIN..SHORT_MAX && at >= edits.end) edits.replace(at, end, PHONE_PLACEHOLDER)
            i = maxOf(afterWord, end)
        }
        return edits.result()
    }

    private fun isLetterOrDigitBefore(text: String, i: Int): Boolean = charBefore(text, i)?.let { Character.isLetterOrDigit(it) } == true
}

/**
 * The measurement exemption of the phone rule, as code (LogRedaction's MEASUREMENT_KEYS and MEASUREMENT_UNITS): a number
 * right after `size=`, `frame_count: `, `initialDelayMs=` and the like, or right before ` ms`, ` bytes`, `B`, is ours.
 */
internal object Measurement {

    private val WORDS = listOf(
        "ms", "millis", "bytes", "size", "elapsed", "pid", "uid", "version", "length", "duration", "delay", "timeout", "count",
        "frames", "samples",
    )
    private val UNITS = listOf("frames", "samples", "bytes", "ms", "Hz", "kHz", "KB", "MB", "GB")
    private const val MAX_UNIT_SPACES = 4

    /** A measurement key, then `=` or `:`, then at most one space, right before [start]. */
    fun keyBefore(text: String, start: Int): Boolean {
        var at = start
        if (charBefore(text, at) == ' ') at--
        if (charBefore(text, at) != '=' && charBefore(text, at) != ':') return false
        val keyEnd = at - 1
        return WORDS.any { word -> lowerKeyEndsAt(text, keyEnd, word) || camelKeyEndsAt(text, keyEnd, word) }
    }

    /** `…_size`, ` size`, `size` (any case) ending at [keyEnd], starting after a character that is not a letter or digit. */
    private fun lowerKeyEndsAt(text: String, keyEnd: Int, word: String): Boolean {
        val from = keyEnd - word.length
        if (!hasAt(text, from, word, ignoreCase = true)) return false
        return charBefore(text, from)?.let { isAsciiAlnum(it) } != true
    }

    /** `initialDelayMs`: the capitalised word after a lower-case letter or a digit. */
    private fun camelKeyEndsAt(text: String, keyEnd: Int, word: String): Boolean {
        val camel = word.replaceFirstChar { it.uppercaseChar() }
        val from = keyEnd - camel.length
        if (!hasAt(text, from, camel)) return false
        val before = charBefore(text, from) ?: return false
        return before in 'a'..'z' || isAsciiDigit(before)
    }

    /** A unit we emit (or `s`/`B` stuck to the number) right after [end], then a word end. */
    fun unitAfter(text: String, end: Int): Boolean {
        val stuck = charAt(text, end)
        if ((stuck == 's' || stuck == 'B') && charAt(text, end + 1)?.let { isAsciiAlnum(it) || it == '_' } != true) return true
        var at = end
        while (at < text.length && text[at] == ' ' && at - end < MAX_UNIT_SPACES) at++
        return UNITS.any { unit -> hasAt(text, at, unit) && charAt(text, at + unit.length)?.let { isAsciiAlnum(it) || it == '_' } != true }
    }
}
