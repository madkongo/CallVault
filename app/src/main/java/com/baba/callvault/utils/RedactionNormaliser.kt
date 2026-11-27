/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import java.text.Normalizer

/**
 * Steps 0-2 of [Redaction] (design W3-G12 §3.8; security H2, R2-3, R2-4, R3-5, R4-5): the raw cap, then NFKC and a pass
 * by Unicode category over code points, then the 2 KB cut at a token boundary. The result is the text that is matched
 * AND written, so a number cannot hide behind a mark, a space or a digit form the rules do not know.
 *
 * Every step is one pass over the text; nothing here uses a regex.
 */
internal object RedactionNormaliser {

    /** Characters kept before NFKC, which can expand text about 18 times (U+FDFA). Cut at a code-point boundary. */
    const val RAW_CAP_CHARS = 8 * 1024

    /** The highest private-use code point of the BMP block the placeholders use (U+E000-U+F8FF). */
    private const val BMP_PRIVATE_USE_LAST = 0xF8FF

    /** The first [RAW_CAP_CHARS] characters of [text], never ending on half a surrogate pair. */
    fun rawCap(text: String): String {
        if (text.length <= RAW_CAP_CHARS) return text
        val end = if (Character.isHighSurrogate(text[RAW_CAP_CHARS - 1])) RAW_CAP_CHARS - 1 else RAW_CAP_CHARS
        return text.substring(0, end)
    }

    /**
     * Private-use code points stripped (so the placeholders of [RedactionSpans] can never arrive from outside), then NFKC
     * (fullwidth forms, circled and superscript digits), then: format characters (bidi marks and isolates, zero-width
     * space, joiner and non-joiner, word joiner, soft hyphen, BOM, U+061C) and variation selectors removed, every space
     * separator a space, every dash and U+2212 a `-`, and every decimal digit, supplementary planes included, its ASCII
     * digit. Round 2: a line or paragraph separator (U+2028, U+2029) and NEL (U+0085) become a space, and a combining
     * mark (Mn, Me) right after a digit is removed, so `0́5́4́…` is read as one number (a mark on a letter is text and
     * stays; round 3: a mark after anything but a letter is removed). A known text change: Hebrew maqaf U+05BE becomes `-`. An ASCII line is already in this form and is
     * returned as it is, with no allocation.
     */
    fun normalise(text: String): String {
        if (isAscii(text)) return text
        val nfkc = Normalizer.normalize(stripPrivateUse(text), Normalizer.Form.NFKC)
        val out = StringBuilder(nfkc.length)
        var i = 0
        while (i < nfkc.length) {
            val cp = nfkc.codePointAt(i)
            i += Character.charCount(cp)
            appendNormalised(out, cp)
        }
        return out.toString()
    }

    private fun appendNormalised(out: StringBuilder, cp: Int) {
        when (Character.getType(cp)) {
            Character.FORMAT.toInt(), Character.PRIVATE_USE.toInt() -> return
            Character.SPACE_SEPARATOR.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> {
                out.append(' ')
                return
            }
            // A mark stays only on a letter (an accent, Hebrew points); after a digit, a separator or at the start it is
            // dropped, so `0́5́4́` and `054-́455` still read as one number (security S3).
            Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() ->
                if (out.isEmpty() || !Character.isLetter(Character.codePointBefore(out, out.length))) return
            Character.DASH_PUNCTUATION.toInt() -> { out.append('-'); return }
            Character.DECIMAL_DIGIT_NUMBER.toInt() -> {
                val digit = Character.digit(cp, DECIMAL)
                if (digit >= 0) { out.append('0' + digit); return }
            }
        }
        when {
            isVariationSelector(cp) -> Unit
            cp == MINUS_SIGN -> out.append('-')
            cp == NEXT_LINE -> out.append(' ')
            else -> out.appendCodePoint(cp)
        }
    }

    private const val DECIMAL = 10
    private const val MINUS_SIGN = 0x2212
    private const val NEXT_LINE = 0x85

    private fun isVariationSelector(cp: Int) = cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF

    private fun isAscii(text: String): Boolean {
        for (c in text) if (c.code >= 0x80) return false
        return true
    }

    private fun stripPrivateUse(text: String): String {
        var i = 0
        var out: StringBuilder? = null
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val n = Character.charCount(cp)
            if (Character.getType(cp) == Character.PRIVATE_USE.toInt() || cp in 0xE000..BMP_PRIVATE_USE_LAST) {
                if (out == null) out = StringBuilder(text.length).append(text, 0, i)
            } else {
                out?.append(text, i, i + n)
            }
            i += n
        }
        return out?.toString() ?: text
    }

    /**
     * Over [limit] characters: cut so that the text plus [suffix] fits in [limit], back up to the last space, drop the
     * partial token, and append [suffix]. A number straddling the cut therefore goes whole (never a 4-6 digit stub), and
     * the cut, right after a space, can never split a surrogate pair.
     *
     * With no space in the part that fits (a CJK or Thai line, a blob; Kotlin review L3), the first part is kept, cut at a
     * code-point boundary, and any digits and number separators at its end are dropped, so no stub of a number is left.
     */
    fun capAtToken(text: String, limit: Int, suffix: String): String {
        if (text.length <= limit) return text
        val room = limit - suffix.length
        val keep = text.lastIndexOf(' ', room - 1) + 1
        if (keep > 0) return text.substring(0, keep) + suffix
        var end = if (Character.isLowSurrogate(text[room])) room - 1 else room
        while (end > 0 && (text[end - 1] in '0'..'9' || text[end - 1] in NUMBER_JOINERS)) end--
        return text.substring(0, end) + suffix
    }

    private const val NUMBER_JOINERS = "-./_()+"
}
