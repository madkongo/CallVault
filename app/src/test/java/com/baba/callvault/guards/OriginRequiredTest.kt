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
 * G16 §4.2 (H1, checklist 6): every row-creating path states who put the file there. Every `RecordingEntry(` construction and every
 * `recordLocal*` / `markDrive` call in src/main must carry a `RecordingOrigin.<X>` argument (a constant, or an exhaustive `when` over
 * constants). The entity has no Kotlin default, so the compiler already refuses a construction without one; this guard also refuses an
 * origin passed through a variable of unknown provenance, which the compiler would accept.
 */
class OriginRequiredTest {

    private val calls = Regex("""(?<![\w.])(?:RecordingEntry|(?:RecordingCatalog\.)?recordLocal(?:Reporting)?|(?:RecordingCatalog\.)?markDrive)\s*\(""")

    /** Each call in [src] whose argument list names no `RecordingOrigin.` value, as "path:line". Declarations are skipped. */
    internal fun violations(path: String, src: String): List<String> {
        val cl = GuardKit.clean(src)
        val out = ArrayList<String>()
        for (m in calls.findAll(cl.masked)) {
            val before = cl.masked.substring(maxOf(0, m.range.first - 12), m.range.first)
            if (Regex("""\b(?:fun|class)\s+$""").containsMatchIn(before)) continue
            val open = m.range.last
            val close = GuardKit.matching(cl.masked, open)
            if (close < 0) continue
            val args = cl.code.substring(open + 1, close)
            // The origin may be passed on through a parameter that is itself typed RecordingOrigin and required (the catalog's own
            // facade: recordLocal -> recordLocalReporting, and the entity it builds from that parameter).
            val passedOn = (path.endsWith("data/recordings/RecordingCatalog.kt") && Regex("""(?:^|[,(\s])origin\s*(?:=\s*origin\b|[,)]|$)""").containsMatchIn(args)) ||
                // The own-publish drain replays the origin the failed writer stated, read back from the ledger entry.
                (path.endsWith("data/recordings/OwnPublishDrain.kt") && Regex("""\bentry\.origin\b""").containsMatchIn(args))
            if (!args.contains("RecordingOrigin.") && !passedOn) out += "$path:${cl.lineOf(m.range.first)}"
        }
        return out
    }

    @Test
    fun `every RecordingEntry construction, recordLocal and markDrive call in main names its origin`() {
        val found = GuardKit.mainSources().flatMap { (p, s) -> violations(p, s) }
        assertEquals(emptyList<String>(), found)
    }

    @Test
    fun `a fixture without an origin trips it, and one with an origin passes`() {
        val bad = """
            object Rescan { suspend fun f(c: Context) { RecordingCatalog.recordLocal(c, n, u, 1L, 2L) } }
            object Seed { fun g() = RecordingEntry(n, localUri = u) }
            object Sweep { suspend fun h(c: Context) { RecordingCatalog.markDrive(c, n, u, 1L, deleteLocalAfter = false) } }
            object Vary { suspend fun k(c: Context, o: RecordingOrigin) { RecordingCatalog.recordLocal(c, n, u, 1L, 2L, o) } }
        """.trimIndent()
        assertEquals(4, violations("data/Fixture.kt", bad).size)
        val good = """
            object Rescan { suspend fun f(c: Context) { RecordingCatalog.recordLocal(c, n, u, 1L, 2L, RecordingOrigin.FOUND) } }
            object Seed { fun g() = RecordingEntry(n, localUri = u, origin = RecordingOrigin.FOUND) }
            data class RecordingEntry(val displayName: String, val origin: RecordingOrigin)
        """.trimIndent()
        assertTrue(violations("data/Fixture.kt", good).isEmpty())
    }
}
