package com.baba.callvault.guards

import org.junit.Assert.assertTrue
import java.io.File

/** One finding of a guard scan: where, and the source line. */
data class Hit(val line: Int, val text: String)

/** A source file with comments blanked ([code]) and with string and character contents blanked too ([masked]); same length, same offsets. */
class Cleaned(val code: String, val masked: String) {
    fun lineOf(offset: Int): Int = 1 + code.take(offset).count { it == '\n' }
    fun lineText(offset: Int): String = code.lines()[lineOf(offset) - 1].trim()
    fun hit(offset: Int) = Hit(lineOf(offset), lineText(offset))
}

/** A function found in the source: its body is [bodyStart]..[bodyEnd] (inclusive of the braces for a block body). */
class Fn(val name: String, val modifiers: String, val bodyStart: Int, val bodyEnd: Int) {
    val isSuspend get() = Regex("""\bsuspend\b""").containsMatchIn(modifiers)
    val isComposable get() = modifiers.contains("@Composable")
}

/**
 * Shared machinery for the source-scanning guard tests (BabApps #402): the source tree, a comment/string cleaner, brace
 * matching, a function finder, and the baseline-file ratchet.
 *
 * A baseline file lives in src/test/resources/guards/<name>.txt, one line per file: `path count # reason`. A file may not
 * go above its count; a file not listed may have none. Fixers never lower a count by hand: the Gradle task
 * `tightenGuardBaselines` rewrites every count down to the current hit count (system property guards.mode=tighten).
 */
object GuardKit {
    val moduleDir: File = listOf(File("."), File("app")).first { File(it, "src/main/java/com/baba/callvault").isDirectory }
    val mainRoot = File(moduleDir, "src/main/java/com/baba/callvault")
    val baselineDir = File(moduleDir, "src/test/resources/guards")
    val testRoot = File(moduleDir, "src/test/java/com/baba/callvault")

    /** Baselines whose paths are relative to [testRoot] (guards that scan the TEST sources, BabApps #470); all others are main paths. */
    val TEST_SOURCE_BASELINES = setOf("TestIsolation", "SourceTextWindow")

    /** The source root a baseline's paths are relative to. */
    fun rootOf(baselineName: String): File = if (baselineName in TEST_SOURCE_BASELINES) testRoot else mainRoot

    const val SEED_REASON = "pre-W0 baseline; the wave that owns this file lowers it"

    /** Every Kotlin file under the main source tree: path relative to the callvault package, and its text. */
    fun mainSources(): List<Pair<String, String>> = mainRoot.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".kt") }
        .map { it.relativeTo(mainRoot).path to it.readText() }
        .sortedBy { it.first }
        .toList()

    /** Every Kotlin file under the test source tree: path relative to the callvault package, and its text. */
    fun testSources(): List<Pair<String, String>> = testRoot.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".kt") }
        .map { it.relativeTo(testRoot).path to it.readText() }
        .sortedBy { it.first }
        .toList()

    // ---- cleaning ----

    fun clean(src: String): Cleaned {
        val code = StringBuilder(src)
        val masked = StringBuilder(src)
        fun blank(sb: StringBuilder, from: Int, to: Int) {
            for (k in from until minOf(to, sb.length)) if (sb[k] != '\n') sb.setCharAt(k, ' ')
        }
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    val end = src.indexOf('\n', i).let { if (it < 0) n else it }
                    blank(code, i, end); blank(masked, i, end); i = end
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    val end = src.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                    blank(code, i, end); blank(masked, i, end); i = end
                }
                src.startsWith("\"\"\"", i) -> {
                    val end = src.indexOf("\"\"\"", i + 3).let { if (it < 0) n else it + 3 }
                    blank(masked, i + 3, end - 3); i = end
                }
                c == '"' -> {
                    val end = skipString(src, i)
                    blank(masked, i + 1, end - 1); i = end
                }
                c == '\'' -> {
                    val end = skipChar(src, i)
                    blank(masked, i + 1, end - 1); i = end
                }
                else -> i++
            }
        }
        return Cleaned(code.toString(), masked.toString())
    }

    /** Index just after the string literal opening at [start] (a `"`). */
    private fun skipString(s: String, start: Int): Int {
        var i = start + 1
        while (i < s.length) {
            when {
                s[i] == '\\' -> i += 2
                s[i] == '"' -> return i + 1
                s[i] == '$' && i + 1 < s.length && s[i + 1] == '{' -> i = skipTemplate(s, i + 2)
                s[i] == '\n' -> return i
                else -> i++
            }
        }
        return s.length
    }

    private fun skipTemplate(s: String, from: Int): Int {
        var depth = 1
        var i = from
        while (i < s.length && depth > 0) {
            when {
                s[i] == '{' -> { depth++; i++ }
                s[i] == '}' -> { depth--; i++ }
                s[i] == '"' -> i = skipString(s, i)
                else -> i++
            }
        }
        return i
    }

    private fun skipChar(s: String, start: Int): Int {
        // '\n', 'A', 'x'. Anything else (a stray quote) is left alone.
        if (start + 2 < s.length && s[start + 1] != '\\' && s[start + 2] == '\'') return start + 3
        if (start + 1 < s.length && s[start + 1] == '\\') {
            val end = s.indexOf('\'', start + 2)
            if (end in start + 3..start + 8) return end + 1
        }
        return start + 1
    }

    // ---- structure ----

    /** Index of the bracket that closes the one at [open] in [masked], or -1. */
    fun matching(masked: String, open: Int): Int {
        val o = masked[open]
        val c = when (o) { '{' -> '}'; '(' -> ')'; '[' -> ']'; else -> error("not a bracket: $o") }
        var depth = 0
        for (i in open until masked.length) {
            when (masked[i]) {
                o -> depth++
                c -> { depth--; if (depth == 0) return i }
            }
        }
        return -1
    }

    // ---- blocks for source-text tests ----

    /**
     * The block that starts at the first [open] bracket at or after [from] in [src], by bracket matching on the comment- and string-blanked
     * text ([clean], same offsets). Returned as code: comments blanked, strings kept, so a call that is only mentioned in a comment does not
     * count and a growing function never moves the check out of a fixed window (BabApps #470, #477). Fails when [from] is not a position, or
     * the bracket is missing or never closes: a window that silently shrank to nothing would pass for the wrong reason.
     */
    fun blockFrom(src: String, from: Int, open: Char = '{'): String {
        require(from in 0 until src.length) { "marker not found (offset $from)" }
        val cl = clean(src)
        val start = cl.masked.indexOf(open, from)
        require(start >= 0) { "no '$open' after offset $from" }
        val end = matching(cl.masked, start)
        require(end >= 0) { "'$open' at offset $start never closes" }
        return cl.code.substring(start, end + 1)
    }

    /** The innermost `{ }` block that holds offset [at] in [src], as code (see [blockFrom]), and where it starts. */
    fun enclosingBlock(src: String, at: Int): Pair<Int, String> {
        require(at in 0 until src.length) { "marker not found (offset $at)" }
        val cl = clean(src)
        var depth = 0
        var i = at - 1
        while (i >= 0) {
            when (cl.masked[i]) {
                '}' -> depth++
                '{' -> if (depth-- == 0) {
                    val end = matching(cl.masked, i)
                    require(end >= 0) { "block at offset $i never closes" }
                    return i to cl.code.substring(i, end + 1)
                }
            }
            i--
        }
        error("offset $at is not inside a block")
    }

    /** The innermost block that holds both [first] and [second] (the smallest branch around two markers), as code. */
    fun blockHolding(src: String, first: Int, second: Int): String {
        var (start, block) = enclosingBlock(src, maxOf(first, second))
        while (start > minOf(first, second)) {
            val up = enclosingBlock(src, start)
            start = up.first
            block = up.second
        }
        return block
    }

    /** From offset [at] to the end of the innermost block that holds it, as code: "the rest of this function after the marker". */
    fun restOfBlock(src: String, at: Int): String {
        val (start, block) = enclosingBlock(src, at)
        return block.substring(at - start)
    }

    private val FUN = Regex("""\bfun\b[^(){}=;]*?\b(\w+)\s*\(""")

    /** Every function with a body, in source order. Interface and abstract declarations without a body are skipped. */
    fun functions(cl: Cleaned): List<Fn> {
        val m = cl.masked
        val out = mutableListOf<Fn>()
        for (match in FUN.findAll(m)) {
            val open = match.range.last
            val close = matching(m, open).takeIf { it >= 0 } ?: continue
            var j = close + 1
            // Return type, up to the first "{" or "=" on this declaration.
            while (j < m.length && m[j] != '{' && m[j] != '=' && m[j] != '\n' && m[j] != ';') j++
            if (j < m.length && m[j] == '\n') {
                var k = j
                while (k < m.length && (m[k] == '\n' || m[k] == ' ')) k++
                if (k < m.length && (m[k] == '{' || m[k] == '=') && !m.startsWith("==", k)) j = k else continue
            }
            if (j >= m.length || m[j] == ';') continue
            val modsFrom = precedingDeclarationStart(m, match.range.first)
            val mods = cl.code.substring(modsFrom, match.range.first)
            if (m[j] == '{') {
                val end = matching(m, j).takeIf { it >= 0 } ?: continue
                out += Fn(match.groupValues[1], mods, j, end)
            } else {
                out += Fn(match.groupValues[1], mods, j, expressionEnd(m, j, match.range.first))
            }
        }
        return out
    }

    /**
     * Where the modifiers of the `fun` at [funAt] start: its own line, plus any annotation lines directly above it
     * (`@Composable` sits on a line of its own). The previous statement is never part of it: an expression-bodied
     * `suspend fun a() = ...` on the line above must not make the next function suspend.
     */
    private fun precedingDeclarationStart(m: String, funAt: Int): Int {
        var start = m.lastIndexOf('\n', funAt - 1) + 1
        while (start > 0) {
            val prevStart = m.lastIndexOf('\n', start - 2) + 1
            val prev = m.substring(prevStart, start - 1).trim()
            if (!prev.startsWith("@")) break
            start = prevStart
        }
        return start
    }

    /** A line ending in an operator continues; `i++` and `i--` end a statement, they are not a dangling + or -. */
    internal fun continuesOnNextLine(lineBefore: String): Boolean {
        val line = lineBefore.trimEnd()
        if (line.endsWith("++") || line.endsWith("--")) return false
        return CONTINUING_ENDS.any { line.endsWith(it) }
    }

    private val CONTINUING_ENDS = listOf("?:", "&&", "||", "+", "-", "*", "/", "=", ",", ".", "?.")

    /** End of an expression body that starts at [eq]: the first line at bracket depth 0 whose next line is not a continuation. */
    private fun expressionEnd(m: String, eq: Int, funAt: Int): Int {
        val lineStart = m.lastIndexOf('\n', funAt) + 1
        val indent = funAt - lineStart
        var depth = 0
        var i = eq + 1
        while (i < m.length) {
            when (m[i]) {
                '(', '{', '[' -> depth++
                ')', '}', ']' -> { depth--; if (depth < 0) return i }
                '\n' -> if (depth == 0) {
                    // A line that ends in an operator continues on the next one.
                    val before = m.substring(m.lastIndexOf('\n', i - 1) + 1, i).trimEnd()
                    if (continuesOnNextLine(before)) { i++; continue }
                    var k = i + 1
                    while (k < m.length && m[k] == ' ') k++
                    val next = m.substring(k, minOf(m.length, k + 3))
                    val continues = k < m.length && m[k] != '\n' && (k - (i + 1)) > indent &&
                        (next.startsWith(".") || next.startsWith("?.") || next.startsWith("?:") || next.startsWith("&&") ||
                            next.startsWith("||") || next.startsWith("+") || next.startsWith("-") || next.startsWith("else"))
                    if (!continues) return i
                }
            }
            i++
        }
        return m.length
    }

    /**
     * A local `val name = "...template..."` in the same function, before [at], whose name appears as a bare identifier in the call
     * arguments [maskedArgs] (strings blanked): the template is what really reaches the sink or the shell. Returns the
     * declaration's offset and its template text.
     */
    fun localTemplates(cl: Cleaned, fns: List<Fn>, at: Int, maskedArgs: String): List<Pair<Int, String>> {
        val fn = fns.filter { at in it.bodyStart..it.bodyEnd }.minByOrNull { it.bodyEnd - it.bodyStart } ?: return emptyList()
        val before = cl.masked.substring(fn.bodyStart, at)
        val ids = Regex("""(?<![\w.$])([A-Za-z_]\w*)(?![\w(])""").findAll(maskedArgs).map { it.groupValues[1] }.toSet()
        return ids.mapNotNull { id ->
            val decl = Regex("""\b(?:val|var)\s+${Regex.escape(id)}\b[^=\n]*=\s*""").findAll(before).lastOrNull() ?: return@mapNotNull null
            val start = fn.bodyStart + decl.range.last + 1
            if (cl.code.getOrNull(start) != '"') return@mapNotNull null
            val end = if (cl.code.startsWith("\"\"\"", start)) cl.code.indexOf("\"\"\"", start + 3).let { if (it < 0) cl.code.length else it + 3 }
            else cl.code.indexOf('\n', start).let { if (it < 0) cl.code.length else it }
            start to cl.code.substring(start, end)
        }
    }

    /**
     * `{...}` blocks that follow any of [names] (`launch {`, `withTimeout(5) {`): the open-brace offsets.
     *
     * The whitespace runs are possessive (`\s*+`) and each one sits after the token before it. With three plain `\s*` in a
     * row (around the optional `(..)` and `<..>`), a name followed by a long whitespace run and no `{` (an
     * `import ...withContext` line before a file KDoc, which [clean] blanks to spaces) tried every three-way split of that
     * run: cubic, minutes per suite run (BabApps #601). The `(..)` and `<..>` tokens start with a non-space character, so
     * giving whitespace back never helps a match: the possessive form matches exactly the same blocks.
     */
    fun lambdaBlocksAfter(masked: String, names: Regex): List<IntRange> {
        val out = mutableListOf<IntRange>()
        val pattern = Regex("""\b(?:$names)\s*+(\([^{}]*\)\s*+)?(?:<[^>{}]*>\s*+)?\{""")
        for (m in pattern.findAll(masked)) {
            val open = m.range.last
            val close = matching(masked, open)
            if (close > open) out += open..close
        }
        return out
    }

    // ---- baselines ----

    private val LINE = Regex("""^(\S+) (\d+) # (\S.*)$""")

    fun baselineFile(name: String) = File(baselineDir, "$name.txt")

    /** path -> (count, reason). */
    fun readBaseline(name: String): Map<String, Pair<Int, String>> {
        val f = baselineFile(name)
        if (!f.isFile) return emptyMap()
        return f.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.associate { line ->
            val m = LINE.matchEntire(line) ?: error("${f.name}: bad baseline line (want 'path count # reason'): $line")
            m.groupValues[1] to (m.groupValues[2].toInt() to m.groupValues[3])
        }
    }

    private fun writeBaseline(name: String, header: String, entries: Map<String, Pair<Int, String>>) {
        baselineDir.mkdirs()
        val body = entries.entries.sortedBy { it.key }.joinToString("\n") { (k, v) -> "$k ${v.first} # ${v.second}" }
        baselineFile(name).writeText("# $header\n# Format: path count # reason. See docs/dev-notes/guard-baselines.md.\n$body\n")
    }

    private val mode: String = System.getProperty("guards.mode").orEmpty()

    /** The reason a baseline-writing mode may not run, or null. A mode in CI would turn every violation into an accepted baseline. */
    fun modeProblem(mode: String, ciEnv: String?): String? =
        if (mode.isNotEmpty() && !ciEnv.isNullOrEmpty()) "guards.mode='$mode' is set while CI is set: the baseline-writing modes (seed, tighten) are for a developer machine only" else null

    /** Seed only creates a missing baseline; an existing one is an error, since overwriting it would accept every new violation. */
    fun seedProblem(name: String, exists: Boolean): String? =
        if (exists) "guards.mode=seed: $name.txt already exists; delete it on purpose first, or use the tighten task" else null

    init {
        modeProblem(mode, System.getenv("CI"))?.let { error(it) }
    }

    /**
     * Ratchet: [found] (path -> hit count) may not exceed the baseline file [name]; a file not in it may have none.
     * In `guards.mode=tighten` every count is rewritten down to the current count and nothing is asserted; in
     * `guards.mode=seed` (first run of a new guard only) a MISSING file is created from what is found, and an existing one is an
     * error. Both modes fail when the `CI` environment variable is set.
     */
    fun ratchet(name: String, header: String, found: Map<String, List<Hit>>, advice: String) {
        val counts = found.filterValues { it.isNotEmpty() }
        val baseline = readBaseline(name)
        if (mode == "seed") {
            // Seed only CREATES a missing baseline. An existing one is never overwritten: that would accept every new violation.
            seedProblem(name, baselineFile(name).exists())?.let { error(it) }
            writeBaseline(name, header, counts.mapValues { (_, v) -> v.size to SEED_REASON })
            return
        }
        if (mode == "tighten") {
            writeBaseline(name, header, baseline.mapNotNull { (k, v) ->
                val now = counts[k]?.size ?: 0
                if (now == 0) null else k to (minOf(v.first, now) to v.second)
            }.toMap())
            return
        }
        val over = counts.filter { (file, hits) -> hits.size > (baseline[file]?.first ?: 0) }
        val message = over.entries.joinToString("\n") { (file, hits) ->
            "$file: ${hits.size} found, ${baseline[file]?.first ?: 0} allowed\n" + hits.joinToString("\n") { "  line ${it.line}: ${it.text}" }
        }
        assertTrue("$header\n$advice\nA justified exception is a line in guards/$name.txt with a reason.\n$message", over.isEmpty())
    }
}
