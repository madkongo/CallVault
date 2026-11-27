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
 * Test isolation (BabApps #470): at least six full gates on 2026-11-27/28 failed on tests that pass alone, because a test left a
 * WorkManager or rows in the process-wide Room databases behind for the next class in the same JVM fork.
 *
 * This guard scans the TEST sources. Hits (ratchet per file, guards/TestIsolation.txt, paths relative to the test package):
 * 1. A direct `initializeTestWorkManager(` or `closeWorkDatabase(` anywhere but the rule itself: start one with
 *    `IsolatedWorkManagerRule.start(...)`, which also cancels, closes and drops it after the test.
 * 2. An `IsolatedWorkManagerRule(` that is not a `@get:Rule` field: only a rule field is reset by JUnit around every test.
 * 3. A test class (a file with `@Test`) that opens `RecordingDatabase.get(` / `TranscriptDatabase.get(`, or calls a test helper
 *    object that does (QueueTestKit, ...), without an `IsolatedDbRule` field of its own or of a base class it extends.
 *
 * Limit: production code a test calls can still open the databases (the class never names them). The rule's before-step empties
 * whatever is open, so a protected class is safe from such a leaker; the leaker itself is not seen here.
 */
class TestIsolationGuardTest {

    object Scanner {
        val RULE_FILES = setOf("testing/IsolatedWorkManagerRule.kt", "testing/IsolatedDbRule.kt")

        private val wmDirect = Regex("""\b(?:initializeTestWorkManager|closeWorkDatabase)\s*\(""")
        private val wmRuleCtor = Regex("""\bIsolatedWorkManagerRule\s*\(""")
        private val dbOpen = Regex("""\b(?:RecordingDatabase|TranscriptDatabase)\s*\.\s*get\s*\(""")
        private val testAnnotation = Regex("""@Test\b""")
        /** A top-level (unindented) object or class: nested types such as QueueTestKit.Outcome are reached through it. */
        private val declaredType = Regex("""^(?:(?:internal|private|public|abstract|open)\s+)*(?:object|class)\s+(\w+)""", RegexOption.MULTILINE)

        private fun ruleField(rule: String) =
            Regex("""@(?:get:)?Rule\s+(?:(?:private|internal|protected|public|open)\s+)*val\s+\w+(?:\s*:\s*\w+)?\s*=\s*$rule\s*\(""")

        private val wmRuleField = ruleField("IsolatedWorkManagerRule")
        private val dbRuleField = ruleField("IsolatedDbRule")

        /** path -> hits, for every test source (path relative to the test package). */
        fun scan(sources: List<Pair<String, String>>): Map<String, List<Hit>> {
            val cleaned = sources.associate { (p, s) -> p to GuardKit.clean(s) }
            // Test helpers (no @Test) that open a shared database: a test class calling one touches the database too.
            val dbHelpers = cleaned.filter { (p, cl) -> p !in RULE_FILES && !testAnnotation.containsMatchIn(cl.masked) && dbOpen.containsMatchIn(cl.masked) }
                .values.flatMap { cl -> declaredType.findAll(cl.masked).map { it.groupValues[1] }.toList() }.toSet()
            // Classes that declare the DB rule: a subclass inherits it.
            val dbRuleBases = cleaned.values.filter { dbRuleField.containsMatchIn(it.masked) }
                .flatMap { cl -> declaredType.findAll(cl.masked).map { it.groupValues[1] }.toList() }.toSet()
            return cleaned.mapValues { (path, cl) -> if (path in RULE_FILES) emptyList() else scanOne(cl, dbHelpers, dbRuleBases) }
        }

        private fun scanOne(cl: Cleaned, dbHelpers: Set<String>, dbRuleBases: Set<String>): List<Hit> {
            val m = cl.masked
            val hits = mutableListOf<Hit>()
            wmDirect.findAll(m).forEach { hits += cl.hit(it.range.first) }
            val fieldCtors = wmRuleField.findAll(m).map { it.range.last }.toSet()
            wmRuleCtor.findAll(m).filter { it.range.last !in fieldCtors }.forEach { hits += cl.hit(it.range.first) }
            if (testAnnotation.containsMatchIn(m) && !hasDbRule(m, dbRuleBases)) {
                dbOpen.findAll(m).forEach { hits += cl.hit(it.range.first) }
                dbHelpers.forEach { helper -> Regex("""\b$helper\s*\.""").find(m)?.let { hits += cl.hit(it.range.first) } }
            }
            return hits.sortedBy { it.line }
        }

        private fun hasDbRule(masked: String, dbRuleBases: Set<String>): Boolean =
            dbRuleField.containsMatchIn(masked) || dbRuleBases.any { Regex(""":\s*$it\s*\(""").containsMatchIn(masked) }
    }

    @Test
    fun everyTestWorkManagerAndSharedDatabaseIsOwnedByARule() {
        GuardKit.ratchet(
            "TestIsolation",
            "BabApps #470: a test WorkManager or a shared Room database (RecordingDatabase, TranscriptDatabase) used without its isolation rule.",
            Scanner.scan(GuardKit.testSources()),
            "Fix: add `@get:Rule val workManagerRule = IsolatedWorkManagerRule()` and call workManagerRule.start(config) instead of " +
                "WorkManagerTestInitHelper; add `@get:Rule val isolatedDb = IsolatedDbRule()` to a class that opens the databases " +
                "(see com.baba.callvault.testing).",
        )
    }

    @Test
    fun flagsDirectUseAndAcceptsTheRules() {
        val helper = "kit/Kit.kt" to """object Kit { fun rows(c: Context) = RecordingDatabase.get(c).recordingDao() }"""
        val base = "b/Base.kt" to """abstract class Base { @get:Rule val isolatedDb = IsolatedDbRule() }"""
        val sources = listOf(
            helper, base,
            "ok/Good.kt" to """
                class Good {
                    @get:Rule
                    val workManagerRule = IsolatedWorkManagerRule()
                    @get:Rule val isolatedDb = IsolatedDbRule()
                    @Test fun t() { workManagerRule.start(config); RecordingDatabase.get(c); Kit.rows(c) }
                }
            """.trimIndent(),
            "ok/Sub.kt" to """class Sub : Base() { @Test fun t() { TranscriptDatabase.get(c) } }""",
            "ok/Text.kt" to """class Text { @Test fun t() { assertTrue(src.contains("RecordingDatabase.get(context)")) } }""",
            "bad/Wm.kt" to """class Wm { @Test fun t() { WorkManagerTestInitHelper.initializeTestWorkManager(c); WorkManagerTestInitHelper.closeWorkDatabase() } }""",
            "bad/Local.kt" to """class Local { @Test fun t() { val r = IsolatedWorkManagerRule(); r.start() } }""",
            "bad/Db.kt" to """class Db { @Test fun t() { RecordingDatabase.get(c); Kit.rows(c) } }""",
        )
        val counts = Scanner.scan(sources).mapValues { it.value.size }.filterValues { it > 0 }
        assertEquals(mapOf("bad/Wm.kt" to 2, "bad/Local.kt" to 1, "bad/Db.kt" to 2), counts)
    }
}
