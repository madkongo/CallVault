/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G17-C r2 (BabApps #447, H1 + M1, checklist Q39): no code in main may delete a database file, directly or through SQLite's
 * corruption handling. Absolute: no baseline.
 * - `deleteDatabase(` (Context or SQLiteDatabase): removes the file and its -wal, -shm and -journal.
 * - `DefaultDatabaseErrorHandler`: deletes the file on a corruption report.
 * - `SQLiteDatabase.openDatabase(` with fewer than four arguments: no error handler, so Android installs the default one, which
 *   deletes; a "read-only" open is no exception (H1).
 * - Room's own `onCorruption` reached by delegation (`room.onCorruption(` / `super.onCorruption(`): androidx's default deletes.
 */
class NoDatabaseDeleteTest {

    object Scanner {
        private val forms = listOf(
            Regex("""\bdeleteDatabase\s*\("""),
            Regex("""\bDefaultDatabaseErrorHandler\b"""),
            Regex("""\b(room|super|delegate|callback)\s*\.\s*onCorruption\s*\("""),
        )
        private val open = Regex("""\bSQLiteDatabase\s*\.\s*openDatabase\s*\(""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val direct = forms.flatMap { re -> re.findAll(cl.masked).map { cl.hit(it.range.first) }.toList() }
            val opens = open.findAll(cl.masked).filter { topLevelArgs(cl.masked, it.range.last) < 4 }.map { cl.hit(it.range.first) }.toList()
            return direct + opens
        }

        /** The number of top-level arguments of the call whose `(` is at [paren]. */
        private fun topLevelArgs(text: String, paren: Int): Int {
            var depth = 0
            var commas = 0
            var any = false
            for (i in paren until text.length) {
                when (text[i]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> { depth--; if (depth == 0) return if (any) commas + 1 else 0 }
                    ',' -> if (depth == 1) commas++
                    else -> if (depth >= 1 && !text[i].isWhitespace()) any = true
                }
            }
            return Int.MAX_VALUE
        }
    }

    @Test
    fun noCodeInMainDeletesADatabaseFile() {
        val hits = GuardKit.mainSources().flatMap { (path, src) -> Scanner.scan(src).map { "$path:${it.line}: ${it.text}" } }
        assertTrue(
            "A database file must never be deleted (G17-C r2, Q39). Rename it aside (DataSetAside), pass a do-nothing " +
                "DatabaseErrorHandler to every open:\n" + hits.joinToString("\n"),
            hits.isEmpty(),
        )
    }

    @Test
    fun theScannerTripsOnEveryFormButNotOnCommentsStringsOrAFourArgumentOpen() {
        val sample = """
            context.deleteDatabase("recordings.db")
            SQLiteDatabase.deleteDatabase(file)
            val h = DefaultDatabaseErrorHandler()
            val a = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            override fun onCorruption(db: SupportSQLiteDatabase) = room.onCorruption(db)
            override fun onCorruption(db: SupportSQLiteDatabase) { super.onCorruption(db) }
            val ok = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY, KEEP)
            val ok2 = SQLiteDatabase.openDatabase(f(a, b), null, flags(c, d), DatabaseErrorHandler { })
            // context.deleteDatabase("x") in a comment
            val s = "DefaultDatabaseErrorHandler"
        """.trimIndent()
        assertEquals(6, Scanner.scan(sample).size)
    }
}
