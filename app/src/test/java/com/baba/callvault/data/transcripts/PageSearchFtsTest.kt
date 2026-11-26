package com.baba.callvault.data.transcripts

import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-138 / Kotlin M5: a number typed in Persian or Arabic-Indic digits finds the transcript whether the transcript holds ASCII
 * digits or the typed ones, and an ASCII query finds both too. Each form is a plain MATCH of its own (no OR, no parentheses), run on a
 * real FTS4 table and merged in code.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PageSearchFtsTest {

    /** Each expression is its own MATCH; the rows are combined in code, order kept, a row once. */
    private fun hits(query: String, prefixLast: Boolean): List<Int> {
        val db = SQLiteDatabase.create(null)
        try {
            db.execSQL("CREATE VIRTUAL TABLE t USING fts4(body)")
            listOf("call 054 ok", "call \u0660\u0665\u0664 ok", "call 054 no", "call \u0660\u0665\u0664 no", "other ok").forEach {
                db.execSQL("INSERT INTO t(body) VALUES (?)", arrayOf(it))
            }
            val expressions = PageSearch.matchExpressions(query, prefixLast)
            expressions.forEach { assertTrue(it, !it.contains(" OR ") && !it.contains("(")) }
            return expressions.flatMap { expression ->
                db.rawQuery("SELECT rowid FROM t WHERE t MATCH ? ORDER BY rowid", arrayOf(expression)).use { c ->
                    generateSequence { if (c.moveToNext()) c.getInt(0) else null }.toList()
                }
            }.distinct()
        } finally {
            db.close()
        }
    }

    @Test
    fun arabicIndicDigitsFindBothFormsInTheTranscripts() {
        assertEquals(setOf(1, 2, 3, 4), hits("٠٥٤", prefixLast = true).toSet())
    }

    @Test
    fun asciiDigitsFindBothFormsToo() {
        assertEquals(setOf(1, 2, 3, 4), hits("054", prefixLast = true).toSet())
    }

    @Test
    fun theOtherWordsStillNarrowTheResult() {
        assertEquals(setOf(1, 2), hits("٠٥٤ ok", prefixLast = false).toSet())
        assertEquals(setOf(1, 2), hits("ok ٠٥٤", prefixLast = true).toSet())
    }

    @Test
    fun aQueryWithoutDigitsIsUnchanged() {
        assertEquals(setOf(1, 2, 5), hits("ok", prefixLast = false).toSet())
    }
}
