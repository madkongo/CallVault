package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B2 F0b (BabApps #484, design W3-G12B2 §4.4, Q23): the setup journal used to be fed by AppLogger for every line with a
 * setup tag. Moving those lines to SetupLog (SJ1, SJ2) removes the feed, so a line that stays an `AppLogger.x(TAG, ...)` call
 * under a setup tag would silently leave the journal. This guard lists every such call: in a file whose tag is one of
 * SetupJournalPolicy's tags, an `AppLogger.[vdiwe](tag, ...)` call fails unless guard-sites/SetupDebugOnly.tsv holds it,
 * with the reason it may stay debug-only:
 * - `not moved yet (SJ1)` / `not moved yet (SJ2)`: the line moves in that job, and the job empties its rows;
 * - `not moved yet (unassigned)`: the file is in neither list of design §4.3, so its owner is not named yet;
 * - `traced: <process>, <file>:<line>`: the function runs only in the recorder process (a traced fact, never a guess);
 * - `reason: ...`: a per-tick repeat or another reason written out.
 * The file is a ratchet: a row for a site that no longer exists is stale; a new site fails; the total never grows past
 * [CEILING].
 */
class SetupTagLineGuardTest {

    companion object {
        /** The seeded number of rows (F0b). Only ever lowered, by SJ1 and SJ2. */
        const val CEILING = 261

        private val REASON = Regex("""^(?:not moved yet \((?:SJ1|SJ2|unassigned)\)|traced: \S.* \S+\.kt:\d+|reason: \S.*)$""")
    }

    /** One call: where it is, and its row key (file, level, the first 100 characters of what it logs). */
    data class Site(val line: Int, val key: String)

    object Scanner {
        private val CONST = Regex("""\bconst\s+val\s+(\w+)\s*=\s*"(CV:\w+)"""")
        private val CALL = Regex("""\bAppLogger\s*\.\s*([vdiwe])\s*\(""")
        private const val FINGERPRINT_CHARS = 100

        /** The tags SetupJournalPolicy keeps, read from its source (the guard does not depend on the code it checks). */
        fun setupTags(policySource: String): Set<String> {
            val at = policySource.indexOf("TAGS = setOf(")
            require(at >= 0) { "SetupJournalPolicy no longer declares TAGS = setOf(" }
            val cl = GuardKit.clean(policySource)
            val open = policySource.indexOf('(', at)
            val body = cl.code.substring(open, GuardKit.matching(cl.masked, open))
            return Regex(""""(CV:\w+)"""").findAll(body).map { it.groupValues[1] }.toSet()
        }

        /** Constants of the form `NAME = "CV:Tag"`, per file, and `Owner.NAME` across files (Owner is the file's own name). */
        fun consts(sources: List<Pair<String, String>>): Map<String, String> {
            val out = HashMap<String, String>()
            for ((path, src) in sources) {
                val owner = path.substringAfterLast('/').removeSuffix(".kt")
                for (m in CONST.findAll(src)) {
                    out["$path#${m.groupValues[1]}"] = m.groupValues[2]
                    out["$owner.${m.groupValues[1]}"] = m.groupValues[2]
                }
            }
            return out
        }

        fun sites(path: String, src: String, setupTags: Set<String>, consts: Map<String, String>): List<Site> {
            val cl = GuardKit.clean(src)
            val out = mutableListOf<Site>()
            for (m in CALL.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                val args = cl.code.substring(open + 1, close)
                val comma = firstTopLevelComma(cl.masked.substring(open + 1, close))
                val tagExpr = (if (comma < 0) args else args.substring(0, comma)).trim()
                val tag = when {
                    tagExpr.startsWith("\"") -> tagExpr.trim('"')
                    else -> consts["$path#$tagExpr"] ?: consts[tagExpr]
                }
                if (tag == null || tag !in setupTags) continue
                val rest = if (comma < 0) "" else args.substring(comma + 1).replace(Regex("""\s+"""), " ").trim().take(FINGERPRINT_CHARS)
                out += Site(cl.lineOf(m.range.first), "$path\t${m.groupValues[1]}\t$rest")
            }
            return out
        }

        private fun firstTopLevelComma(masked: String): Int {
            var depth = 0
            for ((i, c) in masked.withIndex()) when (c) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) return i
            }
            return -1
        }
    }

    private fun rows(): List<List<String>> =
        File(GuardKit.moduleDir, "src/test/resources/guard-sites/SetupDebugOnly.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }

    @Test
    fun everyAppLoggerCallUnderASetupTagIsListedWithItsReason() {
        val sources = GuardKit.mainSources()
        val policy = sources.first { it.first == "utils/SetupJournalPolicy.kt" }.second
        val tags = Scanner.setupTags(policy)
        assertTrue("the setup tags were not found", tags.size >= 15)
        val consts = Scanner.consts(sources)
        val found = sources.flatMap { (p, s) -> Scanner.sites(p, s, tags, consts).map { "${it.key}" to "$p:${it.line}" } }
        val listed = rows()
        listed.forEach { assertEquals("a row is key TAB key TAB key TAB reason: $it", 4, it.size) }
        val left = listed.groupingBy { it.take(3).joinToString("\t") }.eachCount().toMutableMap()
        val fresh = mutableListOf<String>()
        for ((key, where) in found) {
            val n = left[key] ?: 0
            if (n > 0) left[key] = n - 1 else fresh += "$where\t$key"
        }
        assertEquals(
            "Q23: an AppLogger call under a setup tag is debug-only once SJ2 removes the feed. Move it to SetupLog (SJ1, SJ2), or list it " +
                "in guard-sites/SetupDebugOnly.tsv with a traced process or a reason. Rows to add (path, level, text, reason):",
            emptyList<String>(), fresh,
        )
        assertEquals("stale rows in guard-sites/SetupDebugOnly.tsv (the line moved or changed: remove the row)", emptyList<String>(), left.filterValues { it > 0 }.keys.sorted())
    }

    @Test
    fun everyRowHasAReasonOfAnAllowedForm() {
        val bad = rows().filter { it.size < 4 || !REASON.matches(it[3]) }
        assertEquals("the reason of a row must be one of the allowed forms (see the class comment)", emptyList<List<String>>(), bad)
        assertTrue("the file grew past its ceiling", rows().size <= CEILING)
    }

    @Test
    fun theScannerFindsASetupTagCallAndNothingElse() {
        val tags = setOf("CV:AdbShell", "CV:Grants")
        val consts = Scanner.consts(listOf("a/AdbShell.kt" to "private const val TAG = \"CV:AdbShell\"", "a/Other.kt" to "private const val TAG = \"CV:Other\""))
        fun sites(path: String, src: String) = Scanner.sites(path, src, tags, consts)
        assertEquals(1, sites("a/AdbShell.kt", "fun f() { AppLogger.i(TAG, \"connected to \${x}\") }").size)
        assertTrue(sites("a/AdbShell.kt", "fun f() { AppLogger.i(TAG, \"connected to \${x}\") }").single().key.startsWith("a/AdbShell.kt\ti\t\"connected to "))
        assertEquals(1, sites("b/X.kt", "fun f() { AppLogger.w(\"CV:Grants\", \"x\", e) }").size)
        assertEquals(1, sites("b/X.kt", "fun f() { AppLogger.e(AdbShell.TAG, \"x\") }").size)
        assertEquals(1, sites("a/AdbShell.kt", "fun f() { AppLogger.d(\n    TAG,\n    \"x\",\n) }").size)
        assertEquals(0, sites("a/Other.kt", "fun f() { AppLogger.i(TAG, \"x\") }").size)
        assertEquals(0, sites("a/AdbShell.kt", "fun f() { // AppLogger.i(TAG, \"x\")\n }").size)
        assertEquals(0, sites("a/AdbShell.kt", "fun f() { SetupLog.i(TAG, line) }").size)
        assertEquals(0, sites("a/AdbShell.kt", "fun f() { AppLogger.flush(TAG) }").size)
        assertEquals(setOf("CV:A", "CV:B"), Scanner.setupTags("val TAGS = setOf(\n \"CV:A\",\n \"CV:B\", // c\n)"))
    }

    @Test
    fun theReasonFormsAreChecked() {
        assertTrue(REASON.matches("not moved yet (SJ1)"))
        assertTrue(REASON.matches("traced: recorder process only, PrivilegedGrants.kt:40"))
        assertTrue(REASON.matches("reason: a per-tick repeat the journal's gate would drop"))
        assertTrue(!REASON.matches("fine"))
        assertTrue(!REASON.matches("not moved yet"))
        assertTrue(!REASON.matches("traced: probably the recorder"))
    }
}
