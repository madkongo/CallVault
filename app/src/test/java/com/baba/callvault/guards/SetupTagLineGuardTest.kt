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
 * - `not moved yet (SJ1)` / `not moved yet (SJ2)`: the line moves in that job, and the job empties its rows (both are empty since SJ2);
 * - `not moved yet (unassigned)`: the file is in neither list of design §4.3, so its owner is not named yet;
 * - `traced: <process>, <file>:<line>`: the function runs only in the recorder process (a traced fact, never a guess);
 * - `reason: ...`: a per-tick repeat or another reason written out.
 * The file is a ratchet: a row for a site that no longer exists is stale; a new site fails; the total never grows past
 * [CEILING].
 */
class SetupTagLineGuardTest {

    companion object {
        val MESSAGE_FORM = Regex("""\.message\b|\.localizedMessage\b|toString\(\)|\$\{?(e|ex|t|error|msg)\}?(?![A-Za-z0-9_.(])""")
        /**
         * The exact number of rows left after SJ2 (BabApps #484): the seeded 261 (F0b) fell by SJ1 and by SJ2's 103 sites, leaving 11 - 5 of
         * PrivilegedGrants (traced: the recorder process only), 5 callers' tag-parameter helpers (DeleteLog, BoundedProcess, OptionalPart) and
         * 1 AdbShell String form that R3 still builds from. Only ever lowered.
         */
        const val CEILING = 10

        private val REASON = Regex("""^(?:not moved yet \((?:SJ1|SJ2|unassigned)\)|traced: \S.* \S+\.kt:\d+|reason: \S.*)$""")
    }

    /** One call: where it is, and its row key (file, level, the first 100 characters of what it logs). */
    data class Site(val line: Int, val key: String, val leak: String? = null)

    object Scanner {
        private val CALL = Regex("""\bAppLogger\s*\.\s*([vdiwe])\s*\(""")
        private const val FINGERPRINT_CHARS = 100

        /** The tags the journal keeps, read from the SetupTag enum in SetupJournalPolicy's source (the guard does not depend on the code it checks). */
        fun setupTags(policySource: String): Set<String> {
            val at = policySource.indexOf("enum class SetupTag(")
            require(at >= 0) { "SetupJournalPolicy no longer declares enum class SetupTag(" }
            val cl = GuardKit.clean(policySource)
            val open = policySource.indexOf('{', at)
            val body = cl.code.substring(open, GuardKit.matching(cl.masked, open))
            return Regex(""""(CV:\w+)"""").findAll(body).map { it.groupValues[1] }.toSet()
        }

        /** `[const] val NAME = "text"` or `[const] val NAME = Other.NAME` / `= OTHER`, one per line. */
        private val DECL = Regex("""(?m)\b(?:const\s+)?val\s+(\w+)\s*(?::\s*String\s*)?=\s*(?:"([^"\n]*)"|([A-Za-z_][\w.]*))\s*(?://.*)?$""")
        private val OWNER = Regex("""\b(?:object|class)\s+(\w+)""")

        /**
         * String constants per file (`path#NAME`) and as `Owner.NAME` across files (Owner is the file's own name or an object or
         * class declared in it). A constant that names another constant (`TAG = RecorderLogMarkers.LAUNCHER_TAG`, `TAG = BASE`)
         * is followed, in as many steps as it takes (general review M1, F0b r2). Any string counts, not only `CV:` ones, so a
         * non-setup tag resolves and is told apart from one that cannot be resolved.
         */
        fun consts(sources: List<Pair<String, String>>): Map<String, String> {
            class Decl(val path: String, val owners: List<String>, val name: String, val literal: String?, val ref: String?)
            val decls = sources.flatMap { (path, src) ->
                val cl = GuardKit.clean(src).code
                val owners = listOf(path.substringAfterLast('/').removeSuffix(".kt")) + OWNER.findAll(cl).map { it.groupValues[1] }.toList()
                DECL.findAll(cl).map { m -> Decl(path, owners, m.groupValues[1], m.groups[2]?.value, m.groups[3]?.value) }.toList()
            }
            val out = HashMap<String, String>()
            fun put(d: Decl, value: String) {
                out["${d.path}#${d.name}"] = value
                d.owners.forEach { out["$it.${d.name}"] = value }
            }
            decls.filter { it.literal != null }.forEach { put(it, it.literal!!) }
            repeat(6) {
                for (d in decls.filter { it.ref != null && !out.containsKey("${it.path}#${it.name}") }) {
                    val ref = d.ref!!
                    val value = if (ref.contains('.')) out[ref.split('.').takeLast(2).joinToString(".")] else out["${d.path}#$ref"]
                    if (value != null) put(d, value)
                }
            }
            return out
        }

        private val SIMPLE = Regex("""[A-Za-z_]\w*""")
        private val TYPE_DECL = Regex("""\b(?:object|class)\s+\w+""")

        /** The body of each object or class in [cl]: the brace pair after its name, unless a blank line comes first (a class with no body). */
        private fun typeBodies(cl: Cleaned): List<IntRange> = TYPE_DECL.findAll(cl.masked).mapNotNull { m ->
            val open = cl.masked.indexOf('{', m.range.last)
            if (open < 0 || cl.masked.substring(m.range.last, open).contains(Regex("""\n\s*\n"""))) return@mapNotNull null
            val close = GuardKit.matching(cl.masked, open)
            if (close > open) open..close else null
        }.toList()

        /**
         * The constant [name] as seen from the call at [at]: the declaration in the innermost object or class that holds the call and
         * declares it, else the file's own, so two `TAG` constants in one file each belong to their own object (F0c carry, StorageUsage.kt).
         * A constant that names another is followed the same way. Null when the file declares none, and the caller falls back to [consts].
         */
        fun scoped(cl: Cleaned, at: Int, name: String, consts: Map<String, String>, path: String, depth: Int = 0): String? {
            if (depth > 6) return null
            val decl = Regex("""(?m)\b(?:const\s+)?val\s+${Regex.escape(name)}\s*(?::\s*String\s*)?=\s*(?:"([^"\n]*)"|([A-Za-z_][\w.]*))\s*(?://.*)?$""")
            val decls = decl.findAll(cl.code).toList()
            if (decls.isEmpty()) return null
            val bodies = typeBodies(cl)
            fun holder(pos: Int): IntRange? = bodies.filter { pos > it.first && pos < it.last }.minByOrNull { it.last - it.first }
            val mine = bodies.filter { at > it.first && at < it.last }.sortedBy { it.last - it.first }.firstNotNullOfOrNull { h -> decls.firstOrNull { holder(it.range.first) == h } }
                ?: decls.firstOrNull { holder(it.range.first) == null }
                ?: return null
            mine.groups[1]?.let { return it.value }
            val ref = mine.groups[2]!!.value
            return if (ref.contains('.')) consts[ref.split('.').takeLast(2).joinToString(".")]
            else scoped(cl, mine.range.first, ref, consts, path, depth + 1) ?: consts["$path#$ref"]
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
                    else -> (if (SIMPLE.matches(tagExpr)) scoped(cl, m.range.first, tagExpr, consts, path) else null)
                        ?: consts["$path#$tagExpr"] ?: consts[tagExpr.split('.').takeLast(2).joinToString(".")]
                }
                if (tag != null && tag !in setupTags) continue
                val rest = if (comma < 0) "" else args.substring(comma + 1).replace(Regex("""\s+"""), " ").trim().take(FINGERPRINT_CHARS)
                // A tag that cannot be resolved never skips: it is a site like any other, so a setup call cannot hide behind it.
                val shown = if (tag == null) "<unresolved tag: ${tagExpr.replace(Regex("""\s+"""), " ").take(FINGERPRINT_CHARS)}> $rest" else rest
                out += Site(cl.lineOf(m.range.first), "$path\t${m.groupValues[1]}\t$shown", MessageContext.leak(cl.code, cl.masked, m.range.first, open, close))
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

    /** SJ2 (BabApps #484): no line waits to move any more; a row left is traced to its process or carries a written reason. */
    @Test
    fun noRowIsLeftAsNotMovedYet() {
        assertEquals(emptyList<List<String>>(), rows().filter { it.size >= 4 && it[3].startsWith("not moved yet") })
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
        assertEquals(setOf("CV:A", "CV:B"), Scanner.setupTags("enum class SetupTag(val tag: String) {\n A(\"CV:A\"),\n B(\"CV:B\", neverThinned = true), // c\n}"))
    }

    /** General review M1 (F0b r2): a tag that is another constant is followed, across files, and one that cannot be resolved FAILS. */
    @Test
    fun aTagThatNamesAnotherConstantIsResolved() {
        val tags = setOf("CV:Launcher", "CV:Grants")
        val marks = "a/RecorderLogMarkers.kt" to "object RecorderLogMarkers {\n    const val LAUNCHER_TAG = \"CV:Launcher\"\n}"
        val launcher = "b/RecorderServerLauncher.kt" to "private const val TAG = RecorderLogMarkers.LAUNCHER_TAG\nfun f() { AppLogger.i(TAG, \"launching\") }"
        val consts = Scanner.consts(listOf(marks, launcher))
        // across files, through Owner.NAME
        assertEquals(1, Scanner.sites(launcher.first, launcher.second, tags, consts).size)
        // the same constant used from a third file by its qualified name
        assertEquals(1, Scanner.sites("c/X.kt", "fun f() { AppLogger.w(RecorderLogMarkers.LAUNCHER_TAG, \"x\") }", tags, consts).size)
        // a bare alias in one file, and a chain of two
        val chain = "d/Chain.kt" to "private const val BASE = \"CV:Grants\"\nprivate const val MID = BASE\nprivate const val TAG = MID\nfun f() { AppLogger.e(TAG, \"x\") }"
        assertEquals(1, Scanner.sites(chain.first, chain.second, tags, Scanner.consts(listOf(chain))).size)
        // a non-setup string constant resolves too (and is not a setup call), so it is not an unresolved one
        val plain = "e/W.kt" to "private const val TAG = \"WifiChanges\"\nfun f() { AppLogger.i(TAG, \"x\") }"
        assertEquals(emptyList<Site>(), Scanner.sites(plain.first, plain.second, tags, Scanner.consts(listOf(plain))))
        // a plain `val` string resolves like a const
        val value = "f/V.kt" to "private val TAG = \"CV:Grants\"\nfun f() { AppLogger.d(TAG, \"x\") }"
        assertEquals(1, Scanner.sites(value.first, value.second, tags, Scanner.consts(listOf(value))).size)
    }

    @Test
    fun aTagThatCannotBeResolvedFailsInsteadOfBeingSkipped() {
        val tags = setOf("CV:Grants")
        val consts = Scanner.consts(emptyList())
        val param = Scanner.sites("a/Forwarder.kt", "fun log(tag: String, text: String) { AppLogger.w(tag, \"failed: \" + text) }", tags, consts)
        assertEquals(1, param.size)
        assertTrue(param.single().key, param.single().key.contains("<unresolved tag: tag>"))
        assertEquals(1, Scanner.sites("a/Computed.kt", "fun f() { AppLogger.i(tagFor(x), \"y\") }", tags, consts).size)
        assertEquals(1, Scanner.sites("a/Missing.kt", "fun f() { AppLogger.i(NOWHERE_TAG, \"y\") }", tags, consts).size)
        // a literal and a resolved constant are not unresolved
        assertEquals(0, Scanner.sites("a/Lit.kt", "fun f() { AppLogger.i(\"CV:Other\", \"y\") }", tags, consts).size)
    }

    @Test
    fun theLauncherLinesAreRowsAndNoRowHidesAnUnresolvedTag() {
        val rows = rows()
        assertEquals("RecorderServerLauncher's lines under CV:RecorderLauncher all moved to SetupLog (SJ2): no row is left", 0, rows.count { it[0] == "server/RecorderServerLauncher.kt" })
        assertTrue(rows.filter { it[2].startsWith("<unresolved tag: ") }.all { it[3].startsWith("reason: ") })
    }

    /** F0c carry (rv-g12b2-f0b-r2): two `TAG` constants in one file (StorageUsage.kt) each belong to their own object, never to the last one. */
    @Test
    fun twoTagConstantsInOneFileEachBelongToTheirOwnDeclaration() {
        val tags = setOf("CV:Grants")
        val src = "object A {\n    private const val TAG = \"CV:Grants\"\n    fun f() { AppLogger.i(TAG, \"in a\") }\n}\n" +
            "object B {\n    private const val TAG = \"CV:Other\"\n    fun g() { AppLogger.i(TAG, \"in b\") }\n}\n"
        val swapped = "object B {\n    private const val TAG = \"CV:Other\"\n    fun g() { AppLogger.i(TAG, \"in b\") }\n}\n" +
            "object A {\n    private const val TAG = \"CV:Grants\"\n    fun f() { AppLogger.i(TAG, \"in a\") }\n}\n"
        for (text in listOf(src, swapped)) {
            val sites = Scanner.sites("x/Two.kt", text, tags, Scanner.consts(listOf("x/Two.kt" to text)))
            assertEquals(sites.toString(), 1, sites.size)
            assertTrue(sites.single().key, sites.single().key.contains("in a"))
        }
        // a top-level constant is still seen from an object that declares none of its own
        val top = "private const val TAG = \"CV:Grants\"\nobject C {\n    fun f() { AppLogger.i(TAG, \"in c\") }\n}\n"
        assertEquals(1, Scanner.sites("x/Top.kt", top, tags, Scanner.consts(listOf("x/Top.kt" to top))).size)
    }

    /** F0c (design §11 leak 5): no setup line writes an exception's message; a failure reads as its class and place (FailureText). */
    @Test
    fun noSetupLineCarriesAnExceptionMessage() {
        val leaky = rows().filter { MESSAGE_FORM.containsMatchIn(it[2]) }.map { it.take(3).joinToString(" | ") }
        assertEquals("a setup line prints an exception's message: use FailureText.describe(it) (design §11)", emptyList<String>(), leaky)
    }

    /** F0c round 2: no setup call, read from the source, prints an exception's message, by text, by a local or by `it` of a failure lambda. */
    @Test
    fun noSetupCallInTheSourceLeaksAMessageByContext() {
        val sources = GuardKit.mainSources()
        val tags = Scanner.setupTags(sources.first { it.first == "utils/SetupJournalPolicy.kt" }.second)
        val consts = Scanner.consts(sources)
        val leaks = sources.flatMap { (p, s) -> Scanner.sites(p, s, tags, consts).filter { it.leak != null }.map { "$p:${it.line} ${it.leak}" } }
        assertEquals("a setup line prints an exception's message: use FailureText.describe(it) (design §11)", emptyList<String>(), leaks)
    }

    private fun leakOf(body: String): String? {
        val src = "object X {\n    fun f() {\n$body\n    }\n}\n"
        return Scanner.sites("x/X.kt", src, setOf("T"), Scanner.consts(listOf("x/X.kt" to src))).single().leak
    }

    private fun call(text: String) = "AppLogger.w(\"T\", $text)"

    @Test
    fun aMessageIsRecognisedByContext() {
        val q = "\""
        val failing = mapOf(
            "local msg" to call("${q}a: ${'$'}msg$q"),
            "it.message" to call("${q}a: ${'$'}{it.message}$q"),
            "e" to call("${q}a: ${'$'}e$q"),
            "toString" to call("${q}a: ${'$'}{e.toString()}$q"),
            "localizedMessage" to call("${q}a: ${'$'}{x.localizedMessage}$q"),
            "it in onFailure" to "r.onFailure { ${call("${q}a: ${'$'}it$q")} }",
            "braced it in onFailure" to "r.onFailure { ${call("${q}a: ${'$'}{it}$q")} }",
            "it in getOrElse" to "r.getOrElse { ${call("${q}a: ${'$'}{it}$q")}; 0 }",
            "it in recover" to "r.recover { ${call("${q}a: ${'$'}it$q")}; 0 }",
            "it in exceptionOrNull let" to "r.exceptionOrNull()?.let { ${call("${q}a: ${'$'}it$q")} }",
            "it in a nested if inside onFailure" to "r.onFailure { if (x) { ${call("${q}a: ${'$'}it$q")} } }",
            "catch variable of any name" to "try { g() } catch (boom: Exception) { ${call("${q}a: ${'$'}boom$q")} }",
            "named failure lambda parameter" to "r.onFailure { err -> ${call("${q}a: ${'$'}err$q")} }",
            "failure local from exceptionOrNull" to "val failure = r.exceptionOrNull()\n${call("${q}a: ${'$'}failure$q")}",
            "message local from a throwable" to "val message = e2.message\n${call("${q}a: ${'$'}message$q")}",
        )
        failing.forEach { (name, body) ->
            assertTrue("$name must be flagged: $body", leakOf(body) != null)
        }
        val notLeaks = mapOf(
            "it in forEach over Ints" to "listOf(1, 2).forEach { ${call("${q}n=${'$'}it$q")} }",
            "braced it in map" to "xs.map { ${call("${q}n=${'$'}{it}$q")} }",
            "a log parameter named message" to "val message = \"fixed\"\n${call("${q}a: ${'$'}message$q")}",
            "a fixed word named failure" to "val failure = \"no port answered\"\n${call("${q}a: ${'$'}failure$q")}",
            "describe(it) in onFailure" to "r.onFailure { ${call("${q}a: ${'$'}{FailureText.describe(it)}$q")} }",
            "it of a nested forEach inside onFailure" to "r.onFailure { ns.forEach { ${call("${q}n=${'$'}it$q")} } }",
            "it with explicit lambda params inside onFailure" to "r.onFailure { xs.forEach { n -> ${call("${q}n=${'$'}n$q")} } }",
        )
        notLeaks.forEach { (name, body) -> assertEquals("$name must not be flagged: $body", null, leakOf(body)) }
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
