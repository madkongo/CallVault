package com.baba.callvault.data.transcripts

import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-138 / Kotlin M5: a number typed in Persian or Arabic-Indic digits finds the transcript whether the transcript holds ASCII
 * digits or the typed ones, and an ASCII query finds both too. Run on a real FTS4 table so the OR / AND precedence is the
 * database's, not a guess.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PageSearchFtsTest {

    private fun hits(query: String, prefixLast: Boolean): List<Int> {
        val db = SQLiteDatabase.create(null)
        try {
            db.execSQL("CREATE VIRTUAL TABLE t USING fts4(body)")
            listOf("call 054 ok", "call ٠٥٤ ok", "call 054 no", "call ٠٥٤ no", "other ok").forEach {
                db.execSQL("INSERT INTO t(body) VALUES (?)", arrayOf(it))
            }
            db.rawQuery("SELECT rowid FROM t WHERE t MATCH ? ORDER BY rowid", arrayOf(PageSearch.matchExpression(query, prefixLast))).use { c ->
                return generateSequence { if (c.moveToNext()) c.getInt(0) else null }.toList()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun arabicIndicDigitsFindBothFormsInTheTranscripts() {
        assertEquals(listOf(1, 2, 3, 4), hits("٠٥٤", prefixLast = true))
    }

    @Test
    fun asciiDigitsFindBothFormsToo() {
        assertEquals(listOf(1, 2, 3, 4), hits("054", prefixLast = true))
    }

    @Test
    fun theOtherWordsStillNarrowTheResult() {
        assertEquals(listOf(1, 2), hits("٠٥٤ ok", prefixLast = false))
        assertEquals(listOf(1, 2), hits("ok ٠٥٤", prefixLast = true))
    }

    @Test
    fun aQueryWithoutDigitsIsUnchanged() {
        assertEquals(listOf(1, 2, 5), hits("ok", prefixLast = false))
    }
}
