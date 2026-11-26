/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The pure half of the word search on the Transcripts and Summaries pages: how what is typed
 * becomes an FTS expression, and how a hit's text becomes the excerpt shown under a row.
 */
class PageSearchTest {

    // ---- the MATCH expression ----

    @Test
    fun `each word is quoted so what is typed is words to find, not operators`() {
        assertEquals("\"one\" \"two\"", PageSearch.matchExpression("one two", prefixLast = false))
    }

    @Test
    fun `the last word matches as a prefix while it is still being typed`() {
        // Measured against sqlite's FTS4: a quoted prefix ("בדי"*) matches nothing; a bare one does.
        assertEquals("\"one\" tw*", PageSearch.matchExpression("one tw", prefixLast = true))
        assertEquals("בדי*", PageSearch.matchExpression("בדי", prefixLast = true))
    }

    @Test
    fun `a last word with anything but letters and digits in it is quoted, not prefixed`() {
        // Unquoted, a hyphen or a quote is an operator to FTS and a crash was once the result.
        assertEquals("\"one\" \"t-w\"", PageSearch.matchExpression("one t-w", prefixLast = true))
        assertEquals("\"say\" \"\"\"hi\"", PageSearch.matchExpression("say \"hi", prefixLast = true))
    }

    @Test
    fun `digits typed in another script are searched as plain separate expressions, ASCII first then the scripts`() {
        assertEquals(
            listOf("\"054\"", "\"\u0660\u0665\u0664\"", "\"\u06F0\u06F5\u06F4\""),
            PageSearch.matchExpressions("\u06F0\u06F5\u06F4", prefixLast = false),
        )
        assertEquals(
            listOf("054*", "\u0660\u0665\u0664*", "\u06F0\u06F5\u06F4*"),
            PageSearch.matchExpressions("\u0660\u0665\u0664", prefixLast = true),
        )
        assertEquals("\"054\"", PageSearch.matchExpressions("054", prefixLast = false).first())
    }

    @Test
    fun `under the cap the typed script is kept with ASCII, whichever script it was`() {
        val persian = "\u06F0\u06F5\u06F4"
        val arabic = "\u0660\u0665\u0664"
        // Three digit words would be 27 combinations: cut to 2 forms each (8), ASCII and what was typed.
        val typedPersian = PageSearch.matchExpressions("$persian $persian $persian", prefixLast = false)
        assertEquals(8, typedPersian.size)
        assertTrue(typedPersian.contains("\"$persian\" \"$persian\" \"$persian\""))
        assertTrue(typedPersian.contains("\"054\" \"054\" \"054\""))
        assertTrue(typedPersian.none { it.contains(arabic) })
        val typedArabic = PageSearch.matchExpressions("$arabic $arabic $arabic", prefixLast = false)
        assertTrue(typedArabic.contains("\"$arabic\" \"$arabic\" \"$arabic\""))
        assertTrue(typedArabic.contains("\"054\" \"054\" \"054\""))
        assertTrue(typedArabic.none { it.contains(persian) })
    }

    @Test
    fun `at the last cut only the typed script is searched, never a script the user did not type`() {
        val persian = "\u06F0\u06F5\u06F4"
        val six = PageSearch.matchExpressions((1..6).joinToString(" ") { persian }, prefixLast = false)
        assertEquals(listOf((1..6).joinToString(" ") { "\"$persian\"" }), six)
    }

    @Test
    fun `no expression uses OR or parentheses`() {
        val all = PageSearch.matchExpressions("\u06F0\u06F5\u06F4 ok \u0660\u0665\u0664", prefixLast = true)
        assertTrue(all.size > 1)
        all.forEach { assertTrue(it, !it.contains(" OR ") && !it.contains("(") && !it.contains(")")) }
    }

    @Test
    fun `many digit words do not multiply into more than the cap`() {
        val query = (1..6).joinToString(" ") { "\u06F1\u06F2\u06F3" }
        assertTrue(PageSearch.matchExpressions(query, prefixLast = false).size <= PageSearch.MAX_FORMS)
    }

    @Test
    fun `matchExpression is the typed form`() {
        assertEquals("\"\u06F0\u06F5\u06F4\"", PageSearch.matchExpression("\u06F0\u06F5\u06F4", prefixLast = false))
    }

    @Test
    fun `a word that is not all digits is left as typed`() {
        assertEquals("\"a\u06F5b\"", PageSearch.matchExpression("a\u06F5b", prefixLast = false))
    }

    @Test
    fun `blank input is no expression at all`() {
        assertEquals("", PageSearch.matchExpression("   ", prefixLast = true))
    }

    // ---- the excerpt ----

    @Test
    fun `the excerpt is cut around the first word that matches, with the match marked`() {
        val text = "so I told him that the delivery would come on Tuesday, and he said fine, Tuesday it is"

        val excerpt = PageSearch.excerpt(text, "tuesday", radius = 12)!!

        assertEquals("…uld come on Tuesday, and he sai…", excerpt.text)
        assertEquals("Tuesday", excerpt.text.substring(excerpt.matchStart, excerpt.matchEnd))
    }

    @Test
    fun `a match at the very start or end is not decorated with an ellipsis it does not need`() {
        assertEquals("Tuesday it is", PageSearch.excerpt("Tuesday it is", "tues", radius = 20)!!.text)
        assertEquals("it is Tuesday", PageSearch.excerpt("it is Tuesday", "tues", radius = 20)!!.text)
    }

    @Test
    fun `hebrew matches as typed and is cut on the same rule`() {
        val excerpt = PageSearch.excerpt("אמרתי לו שהמשלוח יגיע ביום שלישי", "שלי", radius = 6)!!

        assertEquals("… ביום שלישי", excerpt.text)
        assertEquals("שלי", excerpt.text.substring(excerpt.matchStart, excerpt.matchEnd))
    }

    @Test
    fun `any of the typed words can be the one shown`() {
        // FTS matched the row on all of them; the excerpt shows whichever comes first in the text.
        val excerpt = PageSearch.excerpt("the cat sat on the mat", "mat cat", radius = 4)!!

        assertEquals("cat", excerpt.text.substring(excerpt.matchStart, excerpt.matchEnd))
    }

    @Test
    fun `a hit whose text does not contain the words is shown from its start rather than hidden`() {
        // FTS folds case and diacritics that a plain search does not; the row still matched.
        val excerpt = PageSearch.excerpt("résumé attached", "resume", radius = 5)!!

        assertEquals("résum…", excerpt.text)
        assertEquals(0, excerpt.matchEnd)
    }

    @Test
    fun `no text is no excerpt`() {
        assertNull(PageSearch.excerpt("   ", "word", radius = 5))
    }

    @Test
    fun `the excerpt finds the number in whichever digits the transcript holds`() {
        assertEquals(5, PageSearch.excerpt("call \u0660\u0665\u0664 ok", "054")!!.matchStart)
        assertEquals(5, PageSearch.excerpt("call 054 ok", "\u06F0\u06F5\u06F4")!!.matchStart)
    }
}
