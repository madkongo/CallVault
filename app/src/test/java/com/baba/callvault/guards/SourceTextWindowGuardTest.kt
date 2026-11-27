/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Fixed-window source-text tests (BabApps #470). A test that reads production source as text and looks only at the next N
 * characters after a marker breaks when someone adds lines to that function: PendingDisarmTest's 6000-character window missed the
 * keep-alive tick's call after G07-B grew the tick (the 2026-11-28 gate). Take the block by brace matching instead
 * (`GuardKit.clean(src).masked` plus `GuardKit.matching`).
 *
 * A test file reads source when it names `src/main`, GuardKit.mainRoot / mainSources, or a `"….kt"` file. In such a file a hit is
 * `.take(N)` / `.takeLast(N)` with a literal N >= [MIN_WINDOW], or `substring(a, a + N)` / `minOf(…, a + N)` with a literal N >=
 * [MIN_WINDOW]. Ratchet per file in guards/SourceTextWindow.txt (paths relative to the test package): the existing windows are
 * listed; a new one fails.
 */
class SourceTextWindowGuardTest {

    object Scanner {
        /** Below this, a literal is a short label or a line count, not a window over a function body. */
        const val MIN_WINDOW = 100

        private val readsSource = Regex("""src/main|\bmainRoot\b|\bmainSources\s*\(|"[\w/.-]+\.kt"""")
        private val take = Regex("""\.take(?:Last)?\(\s*(\d[\d_]*)\s*\)""")
        private val offsetWindow = Regex("""\b(?:substring|minOf)\(\s*[^,()]+(?:\([^()]*\))?\s*,\s*([\w.]+)\s*\+\s*(\d[\d_]*)\s*\)""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            if (!readsSource.containsMatchIn(cl.code)) return emptyList()
            val m = cl.masked
            val takes = take.findAll(m).filter { literal(it.groupValues[1]) >= MIN_WINDOW }
            val windows = offsetWindow.findAll(m).filter { literal(it.groupValues[2]) >= MIN_WINDOW }
            return (takes + windows).map { cl.hit(it.range.first) }.sortedBy { it.line }.toList()
        }

        private fun literal(digits: String): Int = digits.replace("_", "").toIntOrNull() ?: Int.MAX_VALUE
    }

    @Test
    fun noNewFixedWindowsOverSourceText() {
        GuardKit.ratchet(
            "SourceTextWindow",
            "BabApps #470: a test reads production source as text and looks at a fixed number of characters after a marker.",
            GuardKit.testSources().associate { (p, s) -> p to Scanner.scan(s) },
            "Fix: take the function or block by brace matching on GuardKit.clean(src).masked (GuardKit.matching), not a fixed window.",
        )
    }

    @Test
    fun flagsFixedWindowsOnlyInSourceReadingTests() {
        val reads = """
            val src = File(root, "src/main/java/com/baba/callvault/X.kt").readText()
            val a = src.indexOf("fun tick(")
            val w1 = src.substring(a).take(6000)
            val w2 = src.substring(a, a + 1500)
            val w3 = src.substring(a, minOf(src.length, a + 8000))
            val short = src.lines().take(8)
            val label = "${'$'}{hash.take(12)}"
        """.trimIndent()
        val noSource = """val x = list.take(500); val y = s.substring(i, i + 400)"""
        assertEquals(listOf(3, 4, 5), Scanner.scan(reads).map { it.line })
        assertEquals(0, Scanner.scan(noSource).size)
    }
}
