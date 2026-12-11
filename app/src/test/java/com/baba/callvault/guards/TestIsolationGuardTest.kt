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
 *    `IsolatedWorkManagerRule.start(...)`, which also cancels and drops it after the test.
 * 2. An `IsolatedWorkManagerRule(` that is not a `@get:Rule` field: only a rule field is reset by JUnit around every test.
 * 3. A Robolectric test class (only those have a Context to open a database with) that opens `RecordingDatabase.get(` /
 *    `TranscriptDatabase.get(`, or calls a test helper or a production class that does (QueueTestKit, RecordingCatalog,
 *    UserDataStore, ...: every top-level type of a file that names `…Database.get(`), without an `IsolatedDbRule` field of its own
 *    or of a base class it extends.
 *
 * Limit: production code reached through a class that does NOT open the databases itself (two calls deep) is not seen. The rule's
 * before-step empties whatever is open, so a class with the rule is safe from such a leaker; the leaker itself is not seen here,
 * and forkEvery bounds how far it reaches.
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

        private val robolectric = Regex("""\bRobolectricTestRunner\b""")

        private fun typesIn(cls: Collection<Cleaned>): Set<String> =
            cls.flatMap { cl -> declaredType.findAll(cl.masked).map { it.groupValues[1] }.toList() }.toSet()

        /** path -> hits, for every test source (path relative to the test package); [main] is the production source tree. */
        fun scan(sources: List<Pair<String, String>>, main: List<Pair<String, String>>): Map<String, List<Hit>> {
            val cleaned = sources.associate { (p, s) -> p to GuardKit.clean(s) }
            // Test helpers (no @Test) and production classes that open a shared database: a test calling one touches it too.
            val helpers = cleaned.filter { (p, cl) -> p !in RULE_FILES && !testAnnotation.containsMatchIn(cl.masked) && dbOpen.containsMatchIn(cl.masked) }
            val production = main.map { GuardKit.clean(it.second) }.filter { dbOpen.containsMatchIn(it.masked) }
            val dbOpeners = typesIn(helpers.values) + typesIn(production)
            // Base classes: a subclass inherits the DB rule and the Robolectric runner.
            val dbRuleBases = typesIn(cleaned.values.filter { dbRuleField.containsMatchIn(it.masked) })
            val robolectricBases = typesIn(cleaned.values.filter { robolectric.containsMatchIn(it.masked) })
            return cleaned.mapValues { (path, cl) ->
                if (path in RULE_FILES) emptyList() else scanOne(cl, dbOpeners, dbRuleBases, robolectricBases)
            }
        }

        private fun scanOne(cl: Cleaned, dbOpeners: Set<String>, dbRuleBases: Set<String>, robolectricBases: Set<String>): List<Hit> {
            val m = cl.masked
            val hits = mutableListOf<Hit>()
            wmDirect.findAll(m).forEach { hits += cl.hit(it.range.first) }
            val fieldCtors = wmRuleField.findAll(m).map { it.range.last }.toSet()
            wmRuleCtor.findAll(m).filter { it.range.last !in fieldCtors }.forEach { hits += cl.hit(it.range.first) }
            val runsOnRobolectric = robolectric.containsMatchIn(m) || extendsAny(m, robolectricBases)
            if (testAnnotation.containsMatchIn(m) && runsOnRobolectric && !dbRuleField.containsMatchIn(m) && !extendsAny(m, dbRuleBases)) {
                dbOpen.findAll(m).forEach { hits += cl.hit(it.range.first) }
                dbOpeners.forEach { type -> Regex("""(?<![\w.])$type\s*[.(]""").find(m)?.let { hits += cl.hit(it.range.first) } }
            }
            return hits.sortedBy { it.line }
        }

        private fun extendsAny(masked: String, bases: Set<String>): Boolean = bases.any { Regex(""":\s*$it\s*\(""").containsMatchIn(masked) }
    }
    @Test
    fun everyTestWorkManagerAndSharedDatabaseIsOwnedByARule() {
        GuardKit.ratchet(
            "TestIsolation",
            "BabApps #470: a test WorkManager or a shared Room database (RecordingDatabase, TranscriptDatabase) used without its isolation rule.",
            Scanner.scan(GuardKit.testSources(), GuardKit.mainSources()),
            "Fix: add `@get:Rule val workManagerRule = IsolatedWorkManagerRule()` and call workManagerRule.start(config) instead of " +
                "WorkManagerTestInitHelper; add `@get:Rule val isolatedDb = IsolatedDbRule()` to a class that opens the databases " +
                "(see com.baba.callvault.testing).",
        )
    }

    @Test
    fun flagsDirectUseAndAcceptsTheRules() {
        val helper = "kit/Kit.kt" to """object Kit { fun rows(c: Context) = RecordingDatabase.get(c).recordingDao() }"""
        val base = "b/Base.kt" to "@RunWith(RobolectricTestRunner::class)\nabstract class Base { @get:Rule val isolatedDb = IsolatedDbRule() }"
        val main = listOf("data/Catalog.kt" to """object Catalog { fun add(c: Context) = RecordingDatabase.get(c) }""")
        val rl = "@RunWith(RobolectricTestRunner::class)"
        val sources = listOf(
            helper, base,
            "ok/Good.kt" to """
                $rl
                class Good {
                    @get:Rule
                    val workManagerRule = IsolatedWorkManagerRule()
                    @get:Rule val isolatedDb = IsolatedDbRule()
                    @Test fun t() { workManagerRule.start(config); RecordingDatabase.get(c); Kit.rows(c); Catalog.add(c) }
                }
            """.trimIndent(),
            "ok/Sub.kt" to """class Sub : Base() { @Test fun t() { TranscriptDatabase.get(c) } }""",
            "ok/Text.kt" to """$rl class Text { @Test fun t() { assertTrue(src.contains("RecordingDatabase.get(context)")) } }""",
            "ok/Plain.kt" to """class Plain { @Test fun t() { Catalog.parse("x") } }""",
            "bad/Wm.kt" to """class Wm { @Test fun t() { WorkManagerTestInitHelper.initializeTestWorkManager(c); WorkManagerTestInitHelper.closeWorkDatabase() } }""",
            "bad/Local.kt" to """class Local { @Test fun t() { val r = IsolatedWorkManagerRule(); r.start() } }""",
            "bad/Db.kt" to """$rl class Db { @Test fun t() { RecordingDatabase.get(c); Kit.rows(c) } }""",
            "bad/Indirect.kt" to """$rl class Indirect { @Test fun t() { Catalog.add(c) } }""",
        )
        val counts = Scanner.scan(sources, main).mapValues { it.value.size }.filterValues { it > 0 }
        assertEquals(mapOf("bad/Wm.kt" to 2, "bad/Local.kt" to 1, "bad/Db.kt" to 2, "bad/Indirect.kt" to 1), counts)
    }

    /** G04-B round 4: process-wide state (the revival's trace gates) is reset before every Robolectric test, by the shared test application. */
    @Test
    fun theSharedTestApplicationResetsProcessWideStateBeforeEveryTest() {
        val root = listOf("src/test/java/com/baba/callvault", "app/src/test/java/com/baba/callvault").map { java.io.File(it) }.first { it.isDirectory }
        val props = listOf("src/test/resources/robolectric.properties", "app/src/test/resources/robolectric.properties").map { java.io.File(it) }.first { it.exists() }.readText()
        org.junit.Assert.assertTrue(props, props.contains("application=com.baba.callvault.TestApplication"))
        val app = java.io.File(root, "TestApplication.kt").readText()
        org.junit.Assert.assertTrue(app.contains("SharedStateReset.resetAll()"))
        val reset = java.io.File(root, "testing/SharedStateReset.kt").readText()
        org.junit.Assert.assertTrue(reset.contains("AdbShell.forgetTraceGatesForTest()"))
    }
}
