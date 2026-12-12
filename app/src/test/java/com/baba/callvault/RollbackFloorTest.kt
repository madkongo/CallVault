/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * No database may be downgraded under a user who ran 2.5.2 (BabApps #431 round 2, M7; G02-E2 round 2, M1, made MECHANICAL after the
 * floor was missed twice). transcripts.db has no destructive fallback (an older build crashes on launch); recordings.db had one until
 * G17-C (N2-047), and 2.5.1 still drops the merge manifests for good on a downgrade (the hand-out guard prevents that).
 *
 * This test finds EVERY `@Database` class in main, reads its CURRENT schema version (the literal, or the constant it names), checks its
 * exported schema file exists, finds its file name, and fails unless test resource release/db-floors.txt has a
 * "<file>.db vN has no downgrade" line with N at least that version. A future bump cannot pass without its floor.
 */
class RollbackFloorTest {

    private val mainRoot = File("src/main/java")
    private val floorsText: String =
        requireNotNull(javaClass.getResource("/release/db-floors.txt")) { "release/db-floors.txt missing from test resources" }.readText()

    data class Db(val className: String, val fqcn: String, val version: Int, val fileName: String)

    /** Every @Database class in main, with its current version and database file name. */
    private fun databases(): List<Db> = mainRoot.walk().filter { it.isFile && it.extension == "kt" }.mapNotNull { f ->
        val text = f.readText()
        val start = Regex("""@Database\s*\(""").find(text) ?: return@mapNotNull null
        // The annotation's arguments, to its matching parenthesis (they may hold nested parentheses).
        var depth = 0
        var end = start.range.last
        for (i in start.range.last until text.length) {
            if (text[i] == '(') depth++ else if (text[i] == ')') { depth--; if (depth == 0) { end = i; break } }
        }
        val args = text.substring(start.range.last + 1, end)
        // The class the annotation is on: the first class declared after it (other annotations may sit between).
        val className = Regex("""\bclass\s+(\w+)""").find(text, end + 1)!!.groupValues[1]
        val versionExpr = Regex("""version\s*=\s*([\w.]+)""").find(args)!!.groupValues[1]
        val version = versionExpr.toIntOrNull()
            ?: Regex("""const\s+val\s+${Regex.escape(versionExpr.substringAfterLast('.'))}\s*=\s*(\d+)""").find(text)!!.groupValues[1].toInt()
        val pkg = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE).find(text)!!.groupValues[1]
        val fileName = Regex(""""(\w+\.db)"""").find(text)!!.groupValues[1]
        Db(className, "$pkg.$className", version, fileName)
    }.toList()

    /** "<file>.db vN has no downgrade" lines of release/db-floors.txt: file -> N. */
    private fun floors(): Map<String, Int> =
        Regex("""(\w+\.db) v(\d+) has no downgrade; never ship a build below it""").findAll(floorsText)
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }

    @Test
    fun `every database is found - the scan cannot silently see none`() {
        val names = databases().map { it.className }.toSet()
        assertTrue("found $names", names.containsAll(setOf("TranscriptDatabase", "RecordingDatabase")))
    }

    @Test
    fun `every database has an exported schema for its current version`() {
        for (db in databases()) {
            assertTrue("${db.fqcn} v${db.version} has no exported schema", File("schemas/${db.fqcn}/${db.version}.json").isFile)
            val highest = File("schemas/${db.fqcn}").listFiles().orEmpty().mapNotNull { it.name.removeSuffix(".json").toIntOrNull() }.maxOrNull()
            assertEquals("${db.fqcn}: the newest exported schema is not the current version", db.version, highest)
        }
    }

    @Test
    fun `every database has a documented no-downgrade floor at least its current version`() {
        val floors = floors()
        for (db in databases()) {
            val floor = floors[db.fileName]
            assertTrue("${db.fileName} (v${db.version}) has no 'no downgrade' line in release/db-floors.txt", floor != null)
            assertTrue("${db.fileName} is at v${db.version} but its documented floor is v$floor", floor!! >= db.version)
        }
    }

    @Test
    fun `transcripts db never goes below 15`() {
        val t = databases().single { it.className == "TranscriptDatabase" }
        assertTrue("TranscriptDatabase is at version ${t.version}; it must never go below 15 (no downgrade path)", t.version >= 15)
    }

    @Test
    fun `recordings db never goes below 9`() {
        val r = databases().single { it.className == "RecordingDatabase" }
        assertTrue("RecordingDatabase is at version ${r.version}; it must never go below 9 (no downgrade path)", r.version >= 9)
    }
}
