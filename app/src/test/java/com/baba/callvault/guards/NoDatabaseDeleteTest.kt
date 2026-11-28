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
 * G17-C r2 (BabApps #447, H1 + M1, checklist Q39) and r3 (general r2 M1, Kotlin r2 LOW): no code in main may delete or overwrite a
 * database file, directly or through SQLite's or androidx's own recovery. Absolute: no baseline. Every form, each with a sample
 * that must trip it:
 * - `deleteDatabase(` (Context or SQLiteDatabase): removes the file and its -wal, -shm and -journal.
 * - `DefaultDatabaseErrorHandler`: deletes the file on a corruption report.
 * - every `openDatabase(`, `openOrCreateDatabase(` and `SQLiteOpenHelper(` must pass the do-nothing handler (`KEEP`, or an empty
 *   `DatabaseErrorHandler { }`): without one Android installs the default, which deletes; a "read-only" open is no exception (H1).
 * - Room's own `onCorruption` reached by delegation (`room.onCorruption(` / `super.onCorruption(`): androidx's default deletes.
 * - a `Room.databaseBuilder(` whose chain does not name `GuardedOpenHelperFactory` before its `.build()`: Room's helper inherits
 *   androidx's deleting `onCorruption`.
 * - `allowDataLossOnRecovery` set true or passed through: androidx deletes a file when an open fails.
 * - a delete, rename, move, copy or write (`delete`, `deleteRecursively`, `renameTo`, `Files.delete/move/copy`, `writeBytes`,
 *   `FileOutputStream`, `copyTo` ...) in a statement that names a database path, the databases folder, the data folder or a
 *   set-aside set (directly or through a value assigned from one), outside the one module that renames database files
 *   (AsideFiles.kt); inside it, only its sanctioned steps (`rename`, `removeOwn`, `retireJournal`, `writeDurably`).
 * - `removeOwn(` of anything but the journal or the restore request (`journalFile(` / `requestFile(`).
 */
class NoDatabaseDeleteTest {

    object Scanner {
        private val forms = listOf(
            Regex("""\bdeleteDatabase\s*\("""),
            Regex("""\bDefaultDatabaseErrorHandler\b"""),
            Regex("""\b(room|super|delegate|callback)\s*\.\s*onCorruption\s*\("""),
            // Kotlin r2 LOW: androidx.sqlite deletes a file on a failed open when this is on; the factory forces it off.
            Regex("""\ballowDataLossOnRecovery\s*(\(|=)\s*true\b"""),
            Regex("""\.\s*allowDataLossOnRecovery\b(?!\s*(\(|=))"""),
        )

        /** Every open that installs an error handler: it must be the do-nothing one (r2 H1, Q39). */
        private val opens = Regex("""\b(openDatabase|openOrCreateDatabase|SQLiteOpenHelper)\s*\(""")
        private val noOpHandler = Regex("""\bKEEP\b|\bDatabaseErrorHandler\s*\{\s*\}""")

        private val roomBuilder = Regex("""\bRoom\s*\.\s*databaseBuilder\s*\(""")
        private val guardedFactory = Regex("""\.\s*openHelperFactory\s*\(\s*GuardedOpenHelperFactory\s*\(""")
        private val build = Regex("""\.\s*build\s*\(\s*\)""")

        /** What deletes, moves or overwrites a file. */
        private val destructive = Regex(
            """\.\s*(delete|deleteRecursively|deleteOnExit)\s*\(\s*\)|\.\s*renameTo\s*\(|\bFiles\s*\.\s*(delete|deleteIfExists|move|copy|write)\s*\(""" +
                """|\.\s*(writeBytes|writeText|appendBytes|appendText|outputStream|copyTo|copyRecursively|bufferedWriter|printWriter)\s*\(""" +
                """|\bFileOutputStream\s*\(|\bRandomAccessFile\s*\("""
        )

        /** A database path, a set-aside set or the folder that holds them (read on the code with its strings kept). */
        private val dbMarker = Regex(
            """getDatabasePath\s*\(|"databases"|\.db(-wal|-shm|-journal)?"|"-(wal|shm|journal)"|\bdataDir\b|filesDir\s*\.\s*parentFile""" +
                """|\bAsideFiles\s*\.|\bDataSetAside\s*\.|\bDataRestore\s*\.|\bSchemaGuard\s*\.\s*Db\b|\bDB_NAME\b|\bAsideSet\b"""
        )
        private val assignment = Regex("""\b(val|var)\s+(\w+)\s*(:[^=]+)?=(?!=)""")
        private val removeOwn = Regex("""\bremoveOwn\s*\(""")
        private val ownFile = Regex("""^\s*(AsideFiles\s*\.\s*)?(journalFile|requestFile)\s*\(""")

        /** The one module that renames database files (AsideFiles.kt), and the only steps in it that may. */
        private const val SANCTIONED_FILE = "AsideFiles.kt"
        private val SANCTIONED_STEPS = setOf("rename", "removeOwn", "retireJournal", "writeDurably")

        fun scan(src: String): List<Hit> = scan(src, "")

        fun scan(src: String, path: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val direct = forms.flatMap { re -> re.findAll(cl.masked).map { it.range.first }.toList() }
            val badOpens = opens.findAll(cl.masked)
                .filter { m -> !noOpHandler.containsMatchIn(args(cl.masked, m.range.last)) }
                .map { it.range.first }.toList()
            val builders = roomBuilder.findAll(cl.masked).filter { m -> !guardedChain(cl.masked, m.range.first) }.map { it.range.first }.toList()
            val files = if (path.substringAfterLast('/') == SANCTIONED_FILE) moduleHits(cl) else fileHits(cl)
            return (direct + badOpens + builders + files).map { cl.hit(it) }.distinctBy { it.line }.sortedBy { it.line }
        }

        /** The text of the arguments of the call whose `(` is at [paren] (masked), or the rest of the text when unbalanced. */
        private fun args(masked: String, paren: Int): String {
            val close = GuardKit.matching(masked, paren)
            return if (close < 0) masked.substring(paren) else masked.substring(paren, close + 1)
        }

        /** A Room builder is guarded when its chain names the guarded factory before its own `.build()`; a chain that never builds here is not. */
        private fun guardedChain(masked: String, from: Int): Boolean {
            val end = build.find(masked, from)?.range?.last ?: return false
            return guardedFactory.containsMatchIn(masked.substring(from, end))
        }

        /**
         * Outside the module: a delete, move or overwrite in a statement (a line, with its `.`-continuation lines) that names a database
         * path, a set-aside set or the folder, directly or through a value assigned from one; and every `removeOwn` of anything but the
         * journal or request file.
         */
        private fun fileHits(cl: Cleaned): List<Int> {
            val statements = statements(cl)
            val tainted = tainted(statements)
            val touches = { s: Statement -> dbMarker.containsMatchIn(s.code) || tainted.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(s.masked) } }
            val destructiveHits = statements.filter { destructive.containsMatchIn(it.masked) && touches(it) }.map { it.start }
            val ownHits = statements.flatMap { s ->
                removeOwn.findAll(s.masked).filter { m ->
                    val inner = args(s.masked, m.range.last).removePrefix("(").removeSuffix(")")
                    !(ownFile.containsMatchIn(inner) || ownFileValue(statements, inner.trim()))
                }.map { s.start }.toList()
            }
            return destructiveHits + ownHits
        }

        /** In the module itself: a delete, move or overwrite anywhere but inside its sanctioned steps. */
        private fun moduleHits(cl: Cleaned): List<Int> {
            val allowed = GuardKit.functions(cl).filter { it.name in SANCTIONED_STEPS }.map { it.bodyStart..it.bodyEnd }
            return destructive.findAll(cl.masked).map { it.range.first }.filter { at -> allowed.none { at in it } }.toList()
        }

        private class Statement(val start: Int, val code: String, val masked: String)

        private fun statements(cl: Cleaned): List<Statement> {
            val out = mutableListOf<Statement>()
            var offset = 0
            val codeLines = cl.code.split('\n')
            val maskedLines = cl.masked.split('\n')
            for (i in codeLines.indices) {
                val code = codeLines[i]
                val masked = maskedLines[i]
                val trimmed = masked.trimStart()
                if (out.isNotEmpty() && (trimmed.startsWith(".") || trimmed.startsWith("?."))) {
                    val last = out.removeAt(out.size - 1)
                    out += Statement(last.start, last.code + "\n" + code, last.masked + "\n" + masked)
                } else {
                    out += Statement(offset, code, masked)
                }
                offset += code.length + 1
            }
            return out
        }

        /** Names assigned from a database path or from another such name, to a fixed point. */
        private fun tainted(statements: List<Statement>): Set<String> {
            val names = mutableSetOf<String>()
            var grew = true
            while (grew) {
                grew = false
                for (s in statements) {
                    val m = assignment.find(s.masked) ?: continue
                    val name = m.groupValues[2]
                    if (name in names) continue
                    val rhsCode = s.code.substring(m.range.last + 1)
                    val rhsMasked = s.masked.substring(m.range.last + 1)
                    if (dbMarker.containsMatchIn(rhsCode) || names.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(rhsMasked) }) {
                        names += name
                        grew = true
                    }
                }
            }
            return names
        }

        /** Whether [name] is a value assigned from `journalFile(` or `requestFile(` in this file. */
        private fun ownFileValue(statements: List<Statement>, name: String): Boolean {
            if (!Regex("""^\w+$""").matches(name)) return false
            return statements.any { s ->
                val m = assignment.find(s.masked) ?: return@any false
                m.groupValues[2] == name && ownFile.containsMatchIn(s.masked.substring(m.range.last + 1))
            }
        }
    }

    @Test
    fun noCodeInMainDeletesADatabaseFile() {
        val hits = GuardKit.mainSources().flatMap { (path, src) -> Scanner.scan(src, path).map { "$path:${it.line}: ${it.text}" } }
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

    /**
     * G17-C r3 (general r2 M1, Kotlin r2 LOW): every form that can delete or overwrite a database file, or let a library delete one,
     * trips the scanner. One sample per form, each asserted on its own so a form the scanner misses is named.
     */
    @Test
    fun theScannerTripsOnEveryDeleteOrOverwriteForm() {
        val missed = MUST_TRIP.filter { (_, sample) -> Scanner.scan(sample, "elsewhere/Sample.kt").isEmpty() }.map { it.first }
        assertEquals("forms the scanner does not catch", emptyList<String>(), missed)
    }

    @Test
    fun theScannerLeavesTheSafeFormsAlone() {
        val tripped = SAFE.mapNotNull { (name, sample) -> Scanner.scan(sample, "elsewhere/Sample.kt").takeIf { it.isNotEmpty() }?.let { "$name: $it" } }
        assertEquals("safe forms reported", emptyList<String>(), tripped)
    }

    @Test
    fun onlyTheSanctionedStepsOfTheSetAsideModuleRenameOrDelete() {
        val sanctioned = """
            internal object AsideFiles {
                private fun rename(from: File, to: File): Boolean = renameOverride?.invoke(from, to) ?: from.renameTo(to)
                fun removeOwn(file: File): Boolean = file.delete()
                fun retireJournal(dir: File, fileName: String, nowMs: Long): Boolean {
                    val file = journalFile(dir, fileName)
                    return file.renameTo(File(dir, file.name + ".unreadable"))
                }
                private fun writeDurably(target: File, lines: List<String>): Boolean {
                    val tmp = File(target.parentFile, target.name + ".tmp")
                    FileOutputStream(tmp).use { it.write(1) }
                    if (!tmp.renameTo(target)) throw IOException("not placed")
                    return true
                }
            }
        """.trimIndent()
        assertEquals(emptyList<Hit>(), Scanner.scan(sanctioned, "data/AsideFiles.kt"))
        val added = sanctioned.replace(
            "fun removeOwn(file: File): Boolean = file.delete()",
            "fun removeOwn(file: File): Boolean = file.delete()\n    fun clear(dir: File) { File(dir, base).delete() }",
        )
        assertEquals("a new delete in the module itself trips", 1, Scanner.scan(added, "data/AsideFiles.kt").size)
    }

    private companion object {
        val MUST_TRIP: List<Pair<String, String>> = listOf(
            "Room builder without the guarded factory" to
                "fun open(c: Context) = Room.databaseBuilder(c, X::class.java, \"third.db\").addMigrations(M).build()",
            "Room builder whose chain never builds here" to
                "val b = Room.databaseBuilder(c, X::class.java, \"third.db\")",
            "SQLiteDatabase.openOrCreateDatabase without a handler" to
                "val d = SQLiteDatabase.openOrCreateDatabase(file, null)",
            "Context.openOrCreateDatabase with three arguments" to
                "val d = context.openOrCreateDatabase(\"x.db\", Context.MODE_PRIVATE, null)",
            "openDatabase with OpenParams and no handler" to
                "val d = SQLiteDatabase.openDatabase(file, SQLiteDatabase.OpenParams.Builder().setOpenFlags(1).build())",
            "openDatabase with a handler that does something" to
                "val d = SQLiteDatabase.openDatabase(p, null, 1, DatabaseErrorHandler { it.close(); File(it.path).delete() })",
            "an SQLiteOpenHelper without the do-nothing handler" to
                "class H(c: Context) : SQLiteOpenHelper(c, \"x.db\", null, 1)",
            "allowDataLossOnRecovery(true)" to
                "val cfg = Configuration.builder(c).name(n).callback(cb).allowDataLossOnRecovery(true).build()",
            "allowDataLossOnRecovery = true" to
                "val cfg = Configuration(c, n, cb, false, allowDataLossOnRecovery = true)",
            "allowDataLossOnRecovery passed through" to
                "delegate.create(Configuration(c, n, cb, configuration.useNoBackupDirectory, configuration.allowDataLossOnRecovery))",
            "delete of a database path" to
                "context.getDatabasePath(\"recordings.db\").delete()",
            "delete of a companion in the databases folder" to
                "val dir = context.getDatabasePath(name).parentFile\nFile(dir, \"recordings.db-wal\").delete()",
            "deleteRecursively of the data folder" to
                "context.dataDir.deleteRecursively()",
            "deleteRecursively of the databases folder" to
                "File(context.filesDir.parentFile, \"databases\").deleteRecursively()",
            "Files.delete of a database" to
                "val db = context.getDatabasePath(name)\njava.nio.file.Files.delete(db.toPath())",
            "Files.move onto a database" to
                "val live = context.getDatabasePath(name).toPath()\nFiles.move(staged, live, StandardCopyOption.REPLACE_EXISTING)",
            "renameTo onto a live database name" to
                "staging.renameTo(context.getDatabasePath(\"recordings.db\"))",
            "a delete of the set-aside files" to
                "DataSetAside.asideFiles(context, db)\n    .forEach { it.delete() }",
            "removeOwn of a set-aside main file" to
                "AsideFiles.removeOwn(File(dir, set.base))",
            "an overwrite of a database file" to
                "context.getDatabasePath(\"recordings.db\").writeBytes(bytes)",
            "a stream over a database file" to
                "FileOutputStream(context.getDatabasePath(\"transcripts.db\")).use { it.write(b) }",
            "a copy over a database file" to
                "val target = context.getDatabasePath(name)\nsource.copyTo(target, overwrite = true)",
        )

        val SAFE: List<Pair<String, String>> = listOf(
            "a cache folder" to "File(context.cacheDir, \"dl\").deleteRecursively()",
            "the journal" to "AsideFiles.removeOwn(AsideFiles.journalFile(dir, fileName))",
            "the request by name" to "val request = AsideFiles.requestFile(dir, db.fileName)\nAsideFiles.removeOwn(request)",
            "the guarded builder" to
                "Room.databaseBuilder(c, X::class.java, n)\n    .addMigrations(M)\n    .openHelperFactory(GuardedOpenHelperFactory(c, SchemaGuard.Db.RECORDINGS))\n    .build()",
            "an in-memory builder" to "Room.inMemoryDatabaseBuilder(c, X::class.java).build()",
            "data loss forced off" to "Configuration(c, n, cb, false, false)",
            "the do-nothing handler by name" to "SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY, KEEP)",
            "an exists check" to "INSTANCE != null || context.getDatabasePath(DB_NAME).exists()",
            "a rename in the set-aside module's caller" to "if (!AsideFiles.move(dir, fileName, base, Op.SET_ASIDE)) return",
        )
    }
}
