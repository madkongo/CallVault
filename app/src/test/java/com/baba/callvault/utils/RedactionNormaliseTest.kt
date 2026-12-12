/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.RedactionAsserts.always
import com.baba.callvault.utils.RedactionAsserts.assertIdempotent
import com.baba.callvault.utils.RedactionAsserts.assertRedactsNumber
import com.baba.callvault.utils.RedactionAsserts.export
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B0 step 0-2 (design W3-G12 §3.8; security H2, R2-3, R2-4, R3-5, R4-5): the raw cap, private-use stripping, NFKC,
 * the category pass over code points, and the 2 KB cut at a token boundary. The JVM runs the JDK regex engine, not ICU,
 * so these prove the normaliser; RedactionDeviceTest proves the same strings on ICU.
 */
class RedactionNormaliseTest {

    private val number = "0544557278"

    @Test
    fun fullwidthDigitsAndDashAreFolded() = assertRedactsNumber(number, "call from ０５４－４５５－７２７８ ended")

    @Test
    fun circledDigitsAreFolded() = assertRedactsNumber(number, "call from ⓪⑤④-④⑤⑤-⑦②⑦⑧ ended")

    @Test
    fun arabicIndicDigitsAreFolded() = assertRedactsNumber(number, "call from ٠٥٤-٤٥٥-٧٢٧٨ ended")

    @Test
    fun extendedArabicIndicDigitsAreFolded() = assertRedactsNumber(number, "call from ۰۵۴-۴۵۵-۷۲۷۸ ended")

    @Test
    fun devanagariDigitsAreFolded() = assertRedactsNumber(number, "call from ०५४-४५५-७२७८ ended")

    @Test
    fun mathBoldDigitsFromTheSupplementaryPlaneAreFolded() = assertRedactsNumber(number, "call from 𝟎𝟓𝟒-𝟒𝟓𝟓-𝟕𝟐𝟕𝟖 ended")

    @Test
    fun bidiAndZeroWidthMarksInsideANumberAreRemoved() {
        listOf("‏", "‎", "‍", "​", "‌", "⁠", "­", "﻿", "؜", "‫", "⁦")
            .forEach { mark -> assertRedactsNumber(number, "call from 054${mark}455${mark}7278 ended") }
    }

    @Test
    fun aVariationSelectorInsideANumberIsRemoved() =
        assertRedactsNumber(number, "call from 054️455️7278 ended")

    @Test
    fun everySpaceSeparatorBecomesASpace() {
        listOf(" ", "　", " ", " ", " ", " ", " ")
            .forEach { space -> assertRedactsNumber(number, "call from 054${space}455${space}7278 ended") }
    }

    @Test
    fun everyDashBecomesAHyphen() {
        listOf("–", "—", "−", "‐", "‑", "﹣", "־")
            .forEach { dash -> assertRedactsNumber(number, "call from 054${dash}455${dash}7278 ended") }
    }

    @Test
    fun theNormalisedTextIsWhatIsWritten() {
        assertEquals("a-b c-d", always("a–b c־d"))
        assertEquals("ab", always("a​b"))
        assertEquals("x 1 2", export("x ① ²"))
    }

    @Test
    fun privateUseCharactersAreStrippedFromTheInput() {
        assertEquals("abcdef", always("abcdef"))
        assertEquals("abcdef", always("abcdef"))
        assertEquals("abcdef", always("abc" + String(Character.toChars(0xF0000)) + "def"))
    }

    @Test
    fun aLongLineIsCutAtATokenBoundaryAndANumberStraddlingTheCutLeavesNothing() {
        // 2036 characters, so the number starts 4 characters before the cut (2048 minus the 8-character suffix).
        val head = "w ".repeat(1018)
        val line = head + "0544557278 tail"
        val out = always(line)
        assertTrue(out.length <= Redaction.LINE_CAP_CHARS)
        assertTrue(out, out.endsWith(Redaction.CUT_SUFFIX))
        assertFalse(out, out.contains("054"))
        assertFalse(out, out.contains("tail"))
        // The digits straddling the cut: none of them survives, not even a 4-6 digit stub.
        assertRedactsNumber(number, line)
    }

    @Test
    fun theCutNeverSplitsASurrogatePair() {
        val line = "a " + "😀".repeat(1500)
        listOf(always(line), export(line)).forEach { out ->
            out.forEachIndexed { i, c ->
                if (Character.isHighSurrogate(c)) assertTrue(i + 1 < out.length && Character.isLowSurrogate(out[i + 1]))
                if (Character.isLowSurrogate(c)) assertTrue(i > 0 && Character.isHighSurrogate(out[i - 1]))
            }
        }
    }

    @Test
    fun aHugeLineIsCappedBeforeNfkcCanExpandIt() {
        // U+FDFA expands to 18 characters under NFKC; 20 KB of it would be 360 KB if normalised whole.
        val line = "ﷺ".repeat(20 * 1024)
        val started = System.nanoTime()
        val out = always(line)
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(out.length <= Redaction.LINE_CAP_CHARS)
        assertTrue("took $tookMs ms", tookMs < 2_000)
        // A number after the raw cap never reaches the output.
        assertRedactsNumber(number, "a".repeat(9 * 1024) + " 0544557278")
    }

    @Test
    fun aMultiLineTextIsCleanedLineByLine() {
        val trace = "java.io.IOException: boom 0544557278\n\tat com.android.internal.os.ZygoteInit.main(ZygoteInit.java:1)"
        val out = export(trace)
        assertRedactsNumber(number, trace)
        assertTrue(out, out.endsWith("\n\tat com.android.internal.os.ZygoteInit.main(ZygoteInit.java:1)"))
    }

    @Test
    fun normalisedSamplesAreIdempotent() {
        listOf(
            "call from ٠٥٤-٤٥٥-٧٢٧٨ ended", "a–b", "x ①", "w ".repeat(1100) + "0544557278", "abcdef",
            "ﷺ".repeat(3000),
        ).forEach { assertIdempotent(it) }
    }

    // ---- round 2 (G12-B0 r2) ----

    @Test
    fun combiningMarksBetweenDigitsAreRemoved() {
        // Kotlin review L2: an acute (Mn) or an enclosing circle (Me) on each digit split the run for the phone rule.
        assertRedactsNumber(number, "call from 0\u03015\u03014\u03014\u03015\u03015\u03017\u03012\u03017\u03018\u0301 ended")
        assertRedactsNumber(number, "call from 0\u20DD5\u20DD4\u20DD-4\u20DD5\u20DD5\u20DD-7\u20DD2\u20DD7\u20DD8\u20DD ended")
        // A mark on a letter (Hebrew vowels, an accent) is text and stays.
        assertEquals("caf\u00E9 \u05E9\u05C1", always("cafe\u0301 \u05E9\u05C1").let { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFC) })
    }

    @Test
    fun lineAndParagraphSeparatorsAndNelAreSpaces() {
        listOf("\u2028", "\u2029", "\u0085").forEach { sep ->
            assertRedactsNumber(number, "call from 054${sep}455${sep}7278 ended")
            assertRedactsNumber("8997201234567890123", "iccid 8997${sep}2012${sep}3456${sep}7890123")
        }
    }

    @Test
    fun aTabJoinsALongIdLikeASpace() {
        assertRedactsNumber("8997201234567890123", "iccid 8997\t2012\t3456\t7890123")
        assertRedactsNumber("12345", "ext\t12345")
    }

    @Test
    fun aLongLineWithNoSpaceKeepsItsFirstPartWithoutADigitStub() {
        val line = "x".repeat(2030) + "0544557278" + "y".repeat(100)
        val out = always(line)
        assertTrue(out, out.endsWith(Redaction.CUT_SUFFIX))
        assertTrue(out, out.startsWith("x".repeat(2000)))
        assertFalse(out, out.contains("054"))
        assertEquals(out, always(out))
        val cjk = "\u4E2D".repeat(3000)
        val cut = always(cjk)
        assertTrue(cut.length in 2000..Redaction.LINE_CAP_CHARS)
        assertTrue(cut.startsWith("\u4E2D\u4E2D"))
        val emoji = "\uD83D\uDE00".repeat(1500)
        always(emoji).dropLast(Redaction.CUT_SUFFIX.length).forEachIndexed { i, c ->
            if (Character.isHighSurrogate(c)) assertTrue(Character.isLowSurrogate(emoji[i + 1]))
        }
    }

    // ---- round 3 (security S3) ----

    @Test
    fun aCombiningMarkAfterASeparatorIsRemoved() {
        assertRedactsNumber(number, "call from 054-\u0301455-7278 ended")
        assertRedactsNumber(number, "call from 054 \u0301455 7278 ended")
        assertRedactsNumber(number, "call from \u0301054 455 7278")
    }
}
