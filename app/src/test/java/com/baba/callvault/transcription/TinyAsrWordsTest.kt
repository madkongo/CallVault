/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** How TinyASR's timed words become transcript lines. Times in the JSON include the native side's 0.5 s lead. Robolectric for org.json. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TinyAsrWordsTest {

    private fun word(text: String, start: Double, end: Double, join: Boolean = false) =
        """{"text":"$text","start":$start,"end":$end${if (join) ""","join":true""" else ""}}"""

    private fun lines(vararg pieces: List<String>) =
        TinyAsrWords.segments(pieces.joinToString(",", "[", "]") { it.joinToString(",", "[", "]") })

    @Test
    fun `nothing heard is no lines`() {
        assertEquals(emptyList<TranscriptSegment>(), TinyAsrWords.segments("[]"))
        assertEquals(emptyList<TranscriptSegment>(), TinyAsrWords.segments("[[]]"))
        assertEquals(emptyList<TranscriptSegment>(), lines(listOf(word(" ", 1.0, 2.0))))
    }

    @Test
    fun `the lead is taken off and never gives a negative time`() {
        val line = lines(listOf(word("Hello", 0.25, 1.0), word("there", 1.0, 1.5))).single()
        assertEquals(TranscriptSegment(0, 1_000, "Hello there"), line)
    }

    @Test
    fun `the lead is the one the native side adds`() {
        val cpp = File("src/main/cpp/tinyasrcv.cpp").readText()
        assertTrue(Regex("""LEAD_SAMPLES = SAMPLE_RATE / 2;""").containsMatchIn(cpp))
    }

    @Test
    fun `a line ends at a sentence mark, and a piece of speech alone does not end one`() {
        val got = lines(
            listOf(word("How", 1.0, 1.2), word("are", 1.2, 1.4)),
            listOf(word("you?", 1.5, 1.8), word("Fine.", 1.9, 2.3)),
        )
        assertEquals(listOf("How are you?", "Fine."), got.map { it.text })
        assertEquals(listOf(500L, 1_400L), got.map { it.startMs })
    }

    @Test
    fun `a decimal point does not end a line, a mark in a script without spaces does`() {
        val number = lines(listOf(word("3.", 1.0, 1.2), word("5", 1.2, 1.4, join = true), word("percent", 1.4, 1.8)))
        assertEquals(listOf("3.5 percent"), number.map { it.text })

        val chinese = lines(listOf(word("你好。", 1.0, 1.4), word("谢谢", 1.4, 1.8, join = true)))
        assertEquals(listOf("你好。", "谢谢"), chinese.map { it.text })
    }

    @Test
    fun `a long pause ends the line, a shorter one only marks where a speaker may have changed`() {
        val got = lines(listOf(word("yes", 1.0, 1.5), word("no", 2.25, 2.5), word("later", 5.0, 5.5)))
        assertEquals(listOf("yes no", "later"), got.map { it.text })
        assertEquals(listOf("yes", "no"), got[0].parts.map { it.text })
        assertEquals(listOf(500L, 1_750L), got[0].parts.map { it.startMs })
        assertTrue(got[1].parts.isEmpty())
    }

    @Test
    fun `speech without marks is still cut into lines, and no word is lost`() {
        val words = (0 until 120).map { word("w$it", it * 0.5, it * 0.5 + 0.5) }
        val got = lines(words)
        assertTrue(got.size > 1)
        assertTrue(got.all { it.endMs - it.startMs <= 15_000 })
        assertEquals((0 until 120).joinToString(" ") { "w$it" }, got.joinToString(" ") { it.text })
    }

    @Test
    fun `joined text without marks is cut too`() {
        val got = lines((0 until 200).map { word("字", it * 0.5, it * 0.5 + 0.5, join = it > 0) })
        assertTrue(got.size > 1)
        assertEquals(200, got.sumOf { it.text.length })
    }
}
