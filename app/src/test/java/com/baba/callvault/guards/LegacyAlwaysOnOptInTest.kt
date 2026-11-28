package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B2 F0b (BabApps #484, design W3-G12B2 §6.1 item 6, §7.1, general review M2 and M3): the opt-in ratchets.
 * - **The header count never rises.** A main file that still calls a String form carries
 *   `@file:OptIn(LegacyAlwaysOnLine::class)`; a batch deletes its files' headers, so the number only goes down.
 * - **Every header file maps to exactly one batch** (guard-sites/G12B2-batches.tsv: batch TAB glob, paths relative to
 *   `com/baba/callvault/`), so a header cannot sit outside every batch's scope.
 * - **The old scanner's derived forwarders are inside the marked set.** While [AlwaysOnLogScanGuardTest.Scanner] exists,
 *   every function it derives as a forwarder of a String into an always-on sink carries `@LegacyAlwaysOnLine`, and so does
 *   every function or constructor that declares a `(String) -> Unit` log parameter it found.
 * Each rule has a sample that must trip it.
 */
class LegacyAlwaysOnOptInTest {

    companion object {
        /** The number of main files that carry the header. Only ever lowered (a batch deletes its files' headers). */
        const val HEADER_CEILING = 193

        val HEADER = Regex("""^@file:OptIn\([^)]*\bLegacyAlwaysOnLine::class""", RegexOption.MULTILINE)
        const val MARKER = "@LegacyAlwaysOnLine"

        val BATCHES = setOf("F", "A1", "SJ1", "A2", "SJ2", "R1", "R2", "R3", "S1", "S2", "D1", "D2")
    }

    private fun batchRows(): List<Pair<String, Regex>> =
        File(GuardKit.moduleDir, "src/test/resources/guard-sites/G12B2-batches.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line -> line.split('\t').let { it[0] to globToRegex(it[1]) } }

    /** `*` is one path segment's characters, `**` is any path. */
    fun globToRegex(glob: String): Regex {
        val sb = StringBuilder()
        var i = 0
        while (i < glob.length) {
            when {
                glob.startsWith("**", i) -> { sb.append(".*"); i += 2 }
                glob[i] == '*' -> { sb.append("[^/]*"); i++ }
                else -> { sb.append(Regex.escape(glob[i].toString())); i++ }
            }
        }
        return Regex(sb.toString())
    }

    private fun headerFiles(): List<String> = GuardKit.mainSources().filter { (_, s) -> HEADER.containsMatchIn(s) }.map { it.first }

    @Test
    fun theHeaderCountNeverRises() {
        val files = headerFiles()
        assertTrue("${files.size} files carry the opt-in header, the ceiling is $HEADER_CEILING: a batch deletes headers, nothing adds one. New: ${files.take(10)}", files.size <= HEADER_CEILING)
    }

    /** Main and debug files that carry the header, as `main/<path>` and `debug/<path>` (relative to com/baba/callvault/). */
    private fun allHeaderFiles(): List<String> {
        val roots = listOf("main" to File(GuardKit.moduleDir, "src/main/java"), "debug" to File(GuardKit.moduleDir, "src/debug/java"))
        return roots.flatMap { (tag, root) ->
            root.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") && HEADER.containsMatchIn(it.readText()) }
                .map { "$tag/" + it.relativeTo(root).path.removePrefix("com/baba/callvault/") }.toList()
        }.sorted()
    }

    private fun listedHeaderFiles(): List<String> =
        File(GuardKit.moduleDir, "src/test/resources/guard-sites/G12B2-headers.tsv").takeIf { it.isFile }?.readLines().orEmpty()
            .filter { it.isNotBlank() && !it.startsWith("#") }.sorted()

    /** What differs between the files found and the list: `+ path` (a new header) and `- path` (a header gone, the list not updated). */
    fun headerDiff(found: List<String>, listed: List<String>): List<String> =
        (found - listed.toSet()).map { "+ $it" } + (listed - found.toSet()).map { "- $it" }

    /**
     * General review L3 (F0b r2): the ratchet is EXACT. The set of files that opt in is listed in guard-sites/G12B2-headers.tsv
     * (main and debug), and a file added OR removed fails. A batch that deletes a header deletes its row in the same commit, so
     * a ceiling that is higher than the real count can never let a new caller file in unnoticed.
     */
    @Test
    fun theOptedInFilesAreExactlyTheListedOnes() {
        assertEquals(
            "the opt-in headers and guard-sites/G12B2-headers.tsv differ: '+' is a file that opted in (not allowed: write a SafeLine), " +
                "'-' is a header a batch deleted (delete its row too)",
            emptyList<String>(), headerDiff(allHeaderFiles(), listedHeaderFiles()),
        )
    }

    @Test
    fun theExactHeaderCheckSeesAnAddedAndARemovedFile() {
        val listed = listOf("main/a/A.kt", "main/b/B.kt")
        assertEquals(emptyList<String>(), headerDiff(listed, listed))
        assertEquals(listOf("+ main/c/C.kt"), headerDiff(listed + "main/c/C.kt", listed))
        assertEquals(listOf("- main/b/B.kt"), headerDiff(listOf("main/a/A.kt"), listed))
        assertEquals(listOf("+ debug/d/D.kt", "- main/b/B.kt"), headerDiff(listOf("main/a/A.kt", "debug/d/D.kt"), listed))
        // The list names exactly the files that carry the header today, and the count never exceeds the ceiling.
        assertTrue(listedHeaderFiles().count { it.startsWith("main/") } <= HEADER_CEILING)
    }

    @Test
    fun everyHeaderFileMapsToExactlyOneBatch() {
        val rows = batchRows()
        assertTrue(rows.isNotEmpty())
        assertTrue("an unknown batch name in G12B2-batches.tsv", rows.all { it.first in BATCHES })
        val problems = headerFiles().mapNotNull { f ->
            // Several rows of ONE batch may overlap (a directory and its subdirectory); two different batches may not.
            val hits = rows.filter { it.second.matches(f.replace('\\', '/')) }.map { it.first }
            if (hits.toSet().size == 1) null else "$f matches batches $hits"
        }
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun everyDerivedForwarderIsMarked() {
        val unmarked = unmarkedForwarders(GuardKit.mainSources())
        assertEquals(
            "a forwarder of a String into an always-on sink must carry $MARKER (design §7.1). Put it on its own line above the declaration " +
                "(`@LegacyAlwaysOnLine constructor(` for a primary constructor).",
            emptyList<String>(), unmarked,
        )
    }

    @Test
    fun theMarkedSetCheckSeesAnUnmarkedForwarder() {
        val bad = "object X {\n    private fun log(line: String) = CallEndLog.record(ctx, line)\n}"
        val good = "object X {\n    @LegacyAlwaysOnLine\n    private fun log(line: String) = CallEndLog.record(ctx, line)\n}"
        val oneLine = "object X {\n    @LegacyAlwaysOnLine private fun log(line: String) = CallEndLog.record(ctx, line)\n}"
        assertEquals(1, unmarkedForwarders(listOf("sample/X.kt" to bad)).size)
        assertEquals(0, unmarkedForwarders(listOf("sample/X.kt" to good)).size)
        assertEquals(0, unmarkedForwarders(listOf("sample/X.kt" to oneLine)).size)
        // A (String) -> Unit log parameter: the declaring function carries it.
        val lambda = "fun run(log: (String) -> Unit) { log(\"x\") }\nfun h() { run(log = { CallEndLog.record(ctx, it) }) }"
        assertEquals(1, unmarkedForwarders(listOf("sample/L.kt" to lambda)).size)
        assertEquals(0, unmarkedForwarders(listOf("sample/L.kt" to lambda.replace("fun run(", "@LegacyAlwaysOnLine\nfun run("))).size)
        // A class whose primary constructor takes the log lambda.
        val ctor = "class Sink(private val onBroken: (String) -> Unit) { fun f() { onBroken(\"x\") } }\nfun h() { Sink(onBroken = { CallEndLog.record(ctx, it) }) }"
        assertEquals(1, unmarkedForwarders(listOf("sample/C.kt" to ctor)).size)
        assertEquals(0, unmarkedForwarders(listOf("sample/C.kt" to ctor.replace("class Sink(", "class Sink @LegacyAlwaysOnLine constructor("))).size)
    }

    @Test
    fun theGlobAndTheHeaderPatternWork() {
        assertTrue(globToRegex("integrations/adb/**").matches("integrations/adb/sub/AdbShell.kt"))
        assertTrue(globToRegex("integrations/adb/Adb*.kt").matches("integrations/adb/AdbShell.kt"))
        assertTrue(!globToRegex("integrations/adb/Adb*.kt").matches("integrations/adb/sub/AdbShell.kt"))
        assertTrue(HEADER.containsMatchIn("package x\n@file:OptIn(LegacyAlwaysOnLine::class)\nimport y"))
        assertTrue(HEADER.containsMatchIn("@file:OptIn(Other::class, qualified.LegacyAlwaysOnLine::class)"))
        assertTrue(!HEADER.containsMatchIn("// @file:OptIn(LegacyAlwaysOnLine::class)"))
    }

    // ---- the derived-forwarder check ----

    private val PARAMS_STRING = Regex("""\w+\s*:\s*String\b(?!\?)""")

    /** `path:line name` of every derived forwarder declaration, and every declaration of a `(String) -> Unit` log parameter, that is not marked. */
    fun unmarkedForwarders(sources: List<Pair<String, String>>): List<String> {
        val derived = AlwaysOnLogScanGuardTest.Scanner.derive(sources)
        val out = mutableListOf<String>()
        for ((path, src) in sources) {
            val names = derived.local[path] ?: continue
            val cl = GuardKit.clean(src)
            val declared = mutableSetOf<Int>()
            for (name in names) {
                val fn = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?${Regex.escape(name)}\s*\(""")
                for (m in fn.findAll(cl.masked)) {
                    val open = m.range.last
                    val close = GuardKit.matching(cl.masked, open)
                    if (close < 0) continue
                    val params = cl.code.substring(open + 1, close)
                    if (!PARAMS_STRING.containsMatchIn(params)) continue
                    if (declared.add(m.range.first) && !marked(cl, m.range.first)) out += "$path:${cl.lineOf(m.range.first)} fun $name"
                }
                // A log lambda parameter: `name: (String) -> Unit` declared in a function or a constructor.
                val lambdaParam = Regex("""\b${Regex.escape(name)}\s*:\s*(?:suspend\s*)?\(String\)\s*->\s*Unit""")
                for (m in lambdaParam.findAll(cl.masked)) {
                    val (start, kind) = enclosingDeclaration(cl, m.range.first) ?: continue
                    if (declared.add(start) && !marked(cl, start)) out += "$path:${cl.lineOf(start)} $kind taking $name"
                }
            }
        }
        return out.sorted()
    }

    /** The `fun`, `class` or `constructor` whose parameter list holds [at]: its offset, and what it is. */
    private fun enclosingDeclaration(cl: Cleaned, at: Int): Pair<Int, String>? {
        var depth = 0
        var i = at - 1
        while (i >= 0) {
            when (cl.masked[i]) {
                ')' -> depth++
                '(' -> if (depth == 0) {
                    val head = cl.masked.substring(maxOf(0, i - 200), i)
                    Regex("""(?:\bfun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?\w+|\bclass\s+\w+(?:<[^>]*>)?(?:\s+(?:@\w+\s+)?(?:(?:internal|private|public|protected)\s+)?constructor)?|\bconstructor)\s*$""").find(head)?.let { m ->
                        return (maxOf(0, i - 200) + m.range.first) to m.value.substringBefore(' ').trim()
                    }
                    return null
                } else depth--
            }
            i--
        }
        return null
    }

    private val MODIFIERS_ONLY = Regex("""(?:(?:public|private|internal|protected|override|open|final|inline|suspend|operator|tailrec)\s*)+""")

    /** The declaration at [at] has the marker on its own line or lines directly above, or on the same line. */
    private fun marked(cl: Cleaned, at: Int): Boolean {
        val lines = cl.code.lines()
        val n = cl.lineOf(at) - 1
        if (lines[n].contains(MARKER)) return true
        var k = n - 1
        while (k >= 0) {
            val t = lines[k].trim()
            if (t.contains(MARKER)) return true
            if (t.startsWith("@") || MODIFIERS_ONLY.matches(t)) k-- else break
        }
        return false
    }
}
