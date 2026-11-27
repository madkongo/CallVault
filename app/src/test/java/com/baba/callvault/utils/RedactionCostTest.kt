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
 * always-on write, so it has a cost budget: a typical line scales linearly (8 KB over 2 KB at most about 6x; the absolute
 * JVM time is only logged, the device numbers come from RedactionDeviceTest on cv-a16). Linearity on adversarial inputs is checked
 * without a clock (gate fix 2026-11-27): the redaction path's regex shapes, the 2 KB cap in front of the matching stage, and correctness
 * (see [theMatchingStageIsLinearOnAdversarialInputs]); the device test still times the ICU run.
 */
class RedactionCostTest {

    private val typical = "2026-11-27 14:05:33.123 [I] CV:Recorder: end-of-call duration probe end (direct): " +
        "stamp=20261110101010000.ogg elapsed=12ms result=97627ms, pid 4242, from +972 54-455-7278 via Kfir.local"

    /**
     * Cost is asserted as scaling, not wall-clock: an 8 KB line of typical text takes at most about 6x a 2 KB one
     * (linear is 4x), median of 7 runs, so a quadratic blow-up fails whatever the machine load. The absolute per-line
     * time is only logged.
     */
    @Test
    fun aTypicalLineScalesLinearlyWithItsLength() {
        val small = build(typical + " ", 2 * 1024)
        val large = build(typical + " ", 8 * 1024)
        fun run(text: String) = Redaction.matchStage(text, Redaction.Target.EXPORT, RedactionAsserts.SALT)
        repeat(300) { run(small); run(large) } // warm up the JIT
        fun medianNanos(text: String): Long = (1..7).map { val t = System.nanoTime(); run(text); System.nanoTime() - t }.sorted()[3]
        val smallNs = medianNanos(small)
        val largeNs = medianNanos(large)
        val line = typical.take(200)
        val started = System.nanoTime()
        repeat(1_000) { Redaction.clean(line, Redaction.Target.EXPORT, RedactionAsserts.SALT) }
        println("RedactionCostTest: ${"%.4f".format((System.nanoTime() - started) / 1e6 / 1_000)} ms per 200-character line (JVM, logged only)")
        println("RedactionCostTest: 2 KB=${smallNs / 1000} us, 8 KB=${largeNs / 1000} us, ratio ${"%.2f".format(largeNs.toDouble() / smallNs)}")
        assertTrue("8 KB took ${largeNs}ns after 2 KB took ${smallNs}ns", largeNs <= smallNs * MAX_8KB_OVER_2KB)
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
        const val MAX_8KB_OVER_2KB = 6.0

        val ADVERSARIAL = listOf(
            "dash-digits" to "0-", "space-digits" to "0 ", "dotted" to "a.", "primary" to "primary:", "hex" to "a1",
            "trunk" to "+972 (0)", "mac-ish" to "aa:", "host-ish" to "x.local.", "kspan" to "k:0", "stamp" to "stamp=2",
        )

        fun build(unit: String, size: Int): String = buildString { while (length < size) append(unit) }.take(size)

        /** The fastest of 7 timed runs after 3 warm-ups: on a shared machine the minimum is the stable estimate. */
        fun fastestNanos(block: () -> Unit): Long {
            repeat(3) { block() }
            return (1..7).minOf { val t = System.nanoTime(); block(); System.nanoTime() - t }
        }
    }
}
