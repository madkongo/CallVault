/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * BabApps #462: the blank-line collapse of a subtitle cue is one pass over the text. It must give exactly what the
 * old pattern `\s*\n\s*\n\s*` gave, and a long run of spaces must cost a pass, not a square.
 */
class CollapseBlankLinesTest {

    private val old = Regex("\\s*\\n\\s*\\n\\s*")

    private fun reference(text: String) = text.replace(old, "\n")

    @Test
    fun `blank lines inside a cue become one line break`() {
        assertEquals("first\nsecond", TranscriptExport.collapseBlankLines("first\n\nsecond"))
        assertEquals("a\nb", TranscriptExport.collapseBlankLines("a \n \t\n  b"))
        assertEquals("a\nb", TranscriptExport.collapseBlankLines("a\r\n\r\nb"))
        assertEquals("a\nb", TranscriptExport.collapseBlankLines("a\n\n\n\nb"))
    }

    @Test
    fun `a single line break and plain spaces are left as they are`() {
        assertEquals("a\nb", TranscriptExport.collapseBlankLines("a\nb"))
        assertEquals("a   b", TranscriptExport.collapseBlankLines("a   b"))
        assertEquals("a \n b", TranscriptExport.collapseBlankLines("a \n b"))
        assertEquals("", TranscriptExport.collapseBlankLines(""))
    }

    @Test
    fun `the edges of the text are handled like the old pattern`() {
        listOf("\n\nabc", "abc\n\n", "\n\n", " \n \n ", "\n", " ").forEach {
            assertEquals(it.replace("\n", "\\n"), reference(it), TranscriptExport.collapseBlankLines(it))
        }
    }

    @Test
    fun `random text with every kind of whitespace gives what the old pattern gave`() {
        val alphabet = listOf("a", "b", " ", " ", "\n", "\n", "\t", "\r", "\u000B", "\u000C", " ", "é", "😀")
        val random = Random(462)
        repeat(3_000) {
            val text = buildString { repeat(random.nextInt(30)) { append(alphabet[random.nextInt(alphabet.size)]) } }
            assertEquals(text.replace("\n", "\\n"), reference(text), TranscriptExport.collapseBlankLines(text))
        }
    }

    @Test
    fun `a very long run of spaces with no second line break is a single pass`() {
        val text = "start\n" + " ".repeat(100_000) + "end"
        val startedAt = System.nanoTime()
        val out = TranscriptExport.collapseBlankLines(text)
        val tookMs = (System.nanoTime() - startedAt) / 1_000_000

        assertEquals(text, out)
        // The old pattern is quadratic on this run; one pass is a few milliseconds. The bound only has to tell them apart.
        assertTrue("took $tookMs ms", tookMs < 2_000)
    }
}
