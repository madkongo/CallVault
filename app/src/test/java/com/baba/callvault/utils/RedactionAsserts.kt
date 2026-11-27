/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse

/** Shared checks for the Redaction tests (G12-B0, BabApps #442). */
internal object RedactionAsserts {

    const val SALT = "0123456789abcdef0123456789abcdef"

    fun always(text: String) = Redaction.clean(text, Redaction.Target.ALWAYS_ON)

    fun export(text: String) = Redaction.clean(text, Redaction.Target.EXPORT, SALT)

    /** Both targets, so a rule is never only in one of them. */
    fun both(text: String): List<String> = listOf(always(text), export(text))

    /**
     * No run of 4 or more digits of [number] (written in ASCII) survives in [out], after NFKC and folding every Unicode digit in
     * [out] to ASCII, so a number cannot come back in another script.
     */
    fun assertNoNumber(number: String, out: String) {
        // NFKC first, so a circled or fullwidth digit (category No, or a compatibility form) counts as its digit too.
        // Combining marks (Mn, Me) are dropped too, so digits split by marks still read as one run.
        val folded = java.text.Normalizer.normalize(out, java.text.Normalizer.Form.NFKC)
        val digits = folded.codePoints().toArray().joinToString("") { cp ->
            when (Character.getType(cp)) {
                Character.DECIMAL_DIGIT_NUMBER.toInt() -> Character.digit(cp, 10).toString()
                Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> ""
                else -> String(Character.toChars(cp))
            }
        }
        val runs = Regex("[0-9]{4,}").findAll(digits).map { it.value }.toList()
        val leaked = runs.filter { run -> (0..run.length - 4).any { number.contains(run.substring(it, it + 4)) } }
        assertEquals("a part of $number survived in: $out", emptyList<String>(), leaked)
    }

    fun assertRedactsNumber(number: String, line: String) = both(line).forEach { assertNoNumber(number, it) }

    fun assertRedactsWords(line: String, vararg words: String) = both(line).forEach { out ->
        words.forEach { assertFalse("'$it' survived in: $out (from: $line)", out.contains(it)) }
    }

    /** [line] comes out byte for byte the same from both targets. */
    fun assertSurvives(line: String) = both(line).forEach { assertEquals("changed: $line", line, it) }

    /** clean(clean(x)) == clean(x), on both targets. */
    fun assertIdempotent(line: String) {
        val a = always(line)
        assertEquals("ALWAYS_ON not idempotent for: $line", a, always(a))
        val e = export(line)
        assertEquals("EXPORT not idempotent for: $line", e, export(e))
        // The export re-cleans the always-on files: that pass must change nothing they already hold.
        assertEquals("the export pass changed an always-on line: $line", a, export(a))
    }
}
