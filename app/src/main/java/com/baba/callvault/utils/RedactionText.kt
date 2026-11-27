/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

/**
 * Builds the result of one left-to-right scanner pass: the spans it replaces, in order and never overlapping. Copies
 * nothing until the first replacement, so a line with nothing to hide costs no allocation.
 */
internal class TextEdits(private val text: String) {
    private var out: StringBuilder? = null
    private var copied = 0

    /** Where the last replacement ended; a scanner never starts a new one before it. */
    val end: Int get() = copied

    fun replace(start: Int, end: Int, with: String) {
        require(start >= copied && end >= start) { "edits out of order" }
        val b = out ?: StringBuilder(text.length + with.length).also { out = it }
        b.append(text, copied, start).append(with)
        copied = end
    }

    fun result(): String = out?.append(text, copied, text.length)?.toString() ?: text
}

/** Character tests shared by the scanners. All are one comparison or one table lookup. */
internal object RedactionChars {

    fun isAsciiDigit(c: Char) = c in '0'..'9'

    fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    fun isLowerHex(c: Char) = c in '0'..'9' || c in 'a'..'f'

    fun isAsciiLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    fun isAsciiAlnum(c: Char) = isAsciiLetter(c) || isAsciiDigit(c)

    /** A letter or digit of any script (one UTF-16 unit; a supplementary letter reads as not one, which only ends a word). */
    fun isWordChar(c: Char) = Character.isLetterOrDigit(c)

    fun charBefore(text: String, i: Int): Char? = if (i > 0) text[i - 1] else null

    fun charAt(text: String, i: Int): Char? = if (i < text.length) text[i] else null

    /** [text] has [word] at [at], case-insensitively for ASCII letters. */
    fun hasAt(text: String, at: Int, word: String, ignoreCase: Boolean = false): Boolean =
        at >= 0 && at + word.length <= text.length && text.regionMatches(at, word, 0, word.length, ignoreCase)

    /** The end of the run of ASCII digits starting at [from]. */
    fun digitsEnd(text: String, from: Int): Int {
        var i = from
        while (i < text.length && isAsciiDigit(text[i])) i++
        return i
    }
}
