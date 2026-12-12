/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B0 (design §3.8 step 5; security R3-1, R4-5, R5-3; brief correction 8). The redactor runs on every AppLogger and
 * always-on write, so it has a cost budget. On the JVM it is checked without a clock (gate fix 2026-11-27): the redaction path's
 * regex shapes, the 2 KB cap in front of the matching stage, and correctness, for typical and adversarial lines. Timing is the
 * device's job: RedactionDeviceTest on cv-a16 measures the ICU run.
 */
class RedactionCostTest {

    private val typical = "2026-11-27 14:05:33.123 [I] CV:Recorder: end-of-call duration probe end (direct): " +
        "stamp=20261110101010000.ogg elapsed=12ms result=97627ms, pid 4242, from +972 54-455-7278 via Kfir.local"

    /**
     * A typical line, checked without a clock (gate fix 2026-11-27, BabApps #442; FIXER-RULES forbid wall-clock assertions, and a
     * timing ratio fails under a loaded gate). Linearity itself is covered by the shape and cap checks of
     * [theMatchingStageIsLinearOnAdversarialInputs]; here:
     * - at 8 KB, [Redaction.clean] hands the matching stage at most [Redaction.LINE_CAP_CHARS] + [Redaction.CUT_SUFFIX] characters,
     *   returns no more than that, and does not withhold the line;
     * - the 200-character line comes out with its phone number and host gone (the work is still done);
     * - 2 KB and 8 KB through [Redaction.matchStage], uncapped, complete with the same answer twice.
     */
    @Test
    fun aTypicalLineScalesLinearlyWithItsLength() {
        val bound = Redaction.LINE_CAP_CHARS + Redaction.CUT_SUFFIX.length
        val seen = ArrayList<Int>()
        Redaction.faultHook = { stage, line -> if (stage == "normalised") seen += line.length }
        val out = try {
            Redaction.clean(build(typical + " ", 8 * 1024), Redaction.Target.EXPORT, RedactionAsserts.SALT)
        } finally {
            Redaction.faultHook = null
        }
        assertTrue("the regex stage saw ${seen.maxOrNull()} chars", seen.isNotEmpty() && seen.all { it <= bound })
        assertTrue("${out.length} chars out", out.length <= bound)
        assertTrue("withheld", !out.startsWith(Redaction.WITHHELD_PREFIX))

        val line = Redaction.clean(typical.take(200), Redaction.Target.EXPORT, RedactionAsserts.SALT)
        assertTrue(line, !line.contains("54-455-7278") && !line.contains("Kfir.local"))

        listOf(2 * 1024, 8 * 1024).forEach { size ->
            val text = build(typical + " ", size)
            val once = Redaction.matchStage(text, Redaction.Target.EXPORT, RedactionAsserts.SALT)
            assertEquals("$size: deterministic", once, Redaction.matchStage(text, Redaction.Target.EXPORT, RedactionAsserts.SALT))
        }
    }

    /**
     * Linear on adversarial inputs, checked without a clock (gate fix 2026-11-27, BabApps #442; FIXER-RULES forbid wall-clock
     * assertions, and the old timing ratio failed under gate load). Three deterministic parts:
     * 1. **Shape.** Every regex on the redaction path (utils/Redaction*.kt, utils/LogRedaction.kt, and TraceText in
     *    integrations/adb/RevivalTrace.kt) passes [com.baba.callvault.guards.RegexCostGuardTest.costProblems], or is one of the
     *    RegexCost baseline's reasoned exceptions for its file (no more than it allows), whose reason relies on the 2 KB cut.
     * 2. **Bound.** Those exceptions may be super-linear, so the input that reaches the regex stage in production is capped: for every
     *    adversarial input at 8 KB, [Redaction.clean] hands the matching stage at most [Redaction.LINE_CAP_CHARS] characters plus
     *    [Redaction.CUT_SUFFIX], and returns no more than that.
     * 3. **Correctness.** Every adversarial input, uncapped at 2, 4 and 8 KB, completes through [Redaction.matchStage] with the same
     *    answer twice and is never withheld by [Redaction.clean].
     */
    @Test
    fun theMatchingStageIsLinearOnAdversarialInputs() {
        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }
        val sources = root.walkTopDown().filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }.sortedBy { it.path }
            .associate { it.relativeTo(root).path to it.readText() }
        val onPath = { p: String ->
            val n = p.removePrefix(PACKAGE_DIR)
            (n.startsWith("utils/Redaction") || n == "utils/LogRedaction.kt" || n == "integrations/adb/RevivalTrace.kt")
        }
        val found = RegexSourceScanner(sources, com.baba.callvault.guards.RegexCostGuardTest.UNRESOLVED).wholePatterns().filter { onPath(it.path) }
        assertTrue("the redaction path's regexes were found (${found.size})", found.size >= 5)
        val problems = found.filter { com.baba.callvault.guards.RegexCostGuardTest.costProblems(it.pattern).isNotEmpty() }
            .groupingBy { it.path.removePrefix(PACKAGE_DIR) }.eachCount()
        // The RegexCost ratchet's reasoned exceptions on this path (TraceText's two version shapes, LogRedaction's EXTENSION_PATTERN and
        // e-mail shapes): each one's reason says the line is cut to 2 KB first, which part 2 then proves.
        val baseline = listOf(java.io.File("src/test/resources/guards/RegexCost.txt"), java.io.File("app/src/test/resources/guards/RegexCost.txt"))
            .first { it.isFile }.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.substringBefore(' ') to line }
        problems.forEach { (file, count) ->
            val entry = baseline[file]
            assertTrue("$file: $count non-linear shape(s) on the redaction path with no reasoned RegexCost exception", entry != null)
            val allowed = entry!!.split(' ')[1].toInt()
            assertTrue("$file: $count non-linear shape(s), the RegexCost exception allows $allowed", count <= allowed)
            assertTrue("$file: its RegexCost reason must rely on the 2 KB cut", entry.contains("2 KB"))
        }

        val seen = ArrayList<Int>()
        Redaction.faultHook = { stage, line -> if (stage == "normalised") seen += line.length }
        try {
            ADVERSARIAL.forEach { (name, unit) ->
                seen.clear()
                val out = Redaction.clean(build(unit, 8 * 1024), Redaction.Target.EXPORT, RedactionAsserts.SALT)
                val bound = Redaction.LINE_CAP_CHARS + Redaction.CUT_SUFFIX.length
                assertTrue("$name: the regex stage saw ${seen.maxOrNull()} chars", seen.isNotEmpty() && seen.all { it <= bound })
                assertTrue("$name: ${out.length} chars out", out.length <= bound)
                assertTrue("$name: withheld", !out.startsWith(Redaction.WITHHELD_PREFIX))
            }
        } finally {
            Redaction.faultHook = null
        }
        ADVERSARIAL.forEach { (name, unit) ->
            SIZES.forEach { size ->
                val text = build(unit, size)
                val once = Redaction.matchStage(text, Redaction.Target.EXPORT, RedactionAsserts.SALT)
                assertEquals("$name at $size: deterministic", once, Redaction.matchStage(text, Redaction.Target.EXPORT, RedactionAsserts.SALT))
            }
        }
    }

    companion object {
        val SIZES = listOf(2 * 1024, 4 * 1024, 8 * 1024)
        private const val PACKAGE_DIR = "com/baba/callvault/"

        val ADVERSARIAL = listOf(
            "dash-digits" to "0-", "space-digits" to "0 ", "dotted" to "a.", "primary" to "primary:", "hex" to "a1",
            "trunk" to "+972 (0)", "mac-ish" to "aa:", "host-ish" to "x.local.", "kspan" to "k:0", "stamp" to "stamp=2",
        )

        fun build(unit: String, size: Int): String = buildString { while (length < size) append(unit) }.take(size)

    }
}
