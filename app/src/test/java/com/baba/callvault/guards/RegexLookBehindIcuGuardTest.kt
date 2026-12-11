package com.baba.callvault.guards

import com.baba.callvault.utils.RegexSourceScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Android compiles every regex with ICU, and ICU needs each look-behind to have a BOUNDED maximum length. It works that
 * length out without skipping a look-ahead inside the look-behind, so `(?<!key=(?=[1-9][0-9]*))` is unbounded there, while
 * the desktop JVM, where the unit tests run, accepts it. That exact shape in LogRedaction's phone rule threw
 * PatternSyntaxException in LogRedaction.<clinit> and crashed CallVault at startup on a OnePlus 9 Pro, Android 14
 * (2026-11-26, review-fixes/2.5.2), with every redaction test green.
 *
 * This guard reads every regex in the main sources as the engine receives it ([RegexSourceScanner.wholePatterns]: the
 * `+`-joined pieces as one pattern, `$CONSTANT` templates filled in from the same file first) and fails on a look-behind
 * that holds:
 * - a nested look-around (`(?=`, `(?!`, `(?<=`, `(?<!`), even a bounded one: keep the rule simple and portable;
 * - an unbounded quantifier: `*`, `+` or `{n,}`.
 * Alternatives, `?`, `{n}` and `{n,m}` are fine. Rewrite "after KEY when the value is V" as two zero-width tests at the
 * same place, `(?>(?<!KEY)|(?!V))`, or decide it in code.
 *
 * No ICU regex runs on the JVM: Robolectric's android-all jar has `com.android.icu.util.regex.PatternNative`, but its
 * methods are native and no host library for them ships, and ICU4J has no regex engine. So this is a source rule, not an
 * ICU compile.
 */
class RegexLookBehindIcuGuardTest {

    @Test
    fun noLookBehindInMainSourcesIsOneIcuRejects() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val sources = root.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
            .sortedBy { it.path }
            .associate { it.relativeTo(root).path to it.readText() }
        val found = RegexSourceScanner(sources).wholePatterns()
        assertTrue("the scanner found almost nothing; is it still reading the sources? (${found.size})", found.size > 50)
        val withLookBehind = found.filter { LOOK_BEHIND.containsMatchIn(it.pattern) }
        assertTrue("the scanner found no look-behind at all; is it still resolving them? (${withLookBehind.size})", withLookBehind.size > 10)

        val hits = found.flatMap { f -> lookBehindProblems(f.pattern).map { f.path.removePrefix(PACKAGE_DIR) to Hit(f.line, it) } }
            .groupBy({ it.first }, { it.second })
        GuardKit.ratchet(
            BASELINE,
            "A look-behind Android's ICU regex engine rejects: a nested look-around or an unbounded quantifier inside it.",
            hits,
            "ICU needs every look-behind to have a bounded maximum length, and the JVM tests cannot see the difference. " +
                "Use (?>(?<!KEY)|(?!VALUE)) instead of (?<!KEY(?=VALUE)), (?:^|[^A-Za-z0-9]) instead of a nested " +
                "(?<![A-Za-z0-9]), and bounded {n,m} instead of * or +.",
        )
    }

    @Test
    fun theCrashingPhoneRulePieceIsCaught() {
        // LogRedaction.kt:107 before the fix, as resolved; ICU stopped "near index 401" of the whole phone rule.
        val crashing = "(?<!(?:(?:(?<![A-Za-z0-9])|(?<=_))(?i:ppid|uptime|tail0|gap0)|(?<=[a-z0-9])(?:Ppid|Uptime))" +
            "[=:]\\s?(?=[1-9][0-9]*(?![-.\\s]?[0-9])))"
        val problems = lookBehindProblems(crashing)
        assertTrue(problems.toString(), problems.any { "unbounded quantifier '*'" in it })
        assertTrue(problems.toString(), problems.any { "nested look-around" in it })
    }

    @Test
    fun eachForbiddenShapeIsCaught() {
        assertEquals(1, lookBehindProblems("(?<!a(?=b))x").size)
        assertEquals(1, lookBehindProblems("(?<=(?<![A-Z])k)x").size)
        assertEquals(1, lookBehindProblems("(?<!ab*)x").size)
        assertEquals(1, lookBehindProblems("(?<=a+)x").size)
        assertEquals(1, lookBehindProblems("(?<!a{2,})x").size)
        assertEquals(1, lookBehindProblems("(?<!a(?:b|c+))x").size)
    }

    @Test
    fun boundedLookBehindsPass() {
        listOf(
            "(?<!\\d)\\d+",
            "(?<![A-Za-z0-9._%+-])[a-z]+",
            "(?<!(?:^|[^A-Za-z0-9])(?i:ms|size)[=:]\\s?)\\d",
            "(?>(?<!k[=:]\\s?)|(?![1-9][0-9]*(?![-.\\s]?[0-9])))\\d",
            "(?<=a{1,3}b?c{2})x",
            "(?<!\\*\\+)x",
            "(?<![*+])x",
            "(?<!\\Qa*\\E)x",
            "(?<!\\p{L}{1,2})x",
            "(?<!a{2}+)x",
            "(?<name>a*)x",
            "(?=a*)(?!b+)x",
        ).forEach { assertEquals(it, emptyList<String>(), lookBehindProblems(it)) }
    }

    @Test
    fun aLookBehindSplitOverTwoPiecesIsReadWhole() {
        val source = "private const val KEY = \"(?=b*)\"\nprivate val R = Regex(\n    \"(?<!a\" +\n        \"\$KEY)x\"\n)"
        val found = RegexSourceScanner(mapOf("A.kt" to source)).wholePatterns().single()
        assertEquals("(?<!a(?=b*))x", found.pattern)
        assertEquals(3, found.line)
        assertEquals(2, lookBehindProblems(found.pattern).size)
    }

    companion object {
        private const val BASELINE = "RegexLookBehindIcu"
        private const val PACKAGE_DIR = "com/baba/callvault/"
        private val LOOK_BEHIND = Regex("""\(\?<[=!]""")

        /** One message per problem inside a look-behind of [pattern], with the look-behind's index. */
        fun lookBehindProblems(pattern: String): List<String> {
            val out = mutableListOf<String>()
            var i = 0
            var classDepth = 0
            while (i < pattern.length) {
                val c = pattern[i]
                when {
                    c == '\\' -> i = afterEscape(pattern, i)
                    classDepth > 0 -> { classDepth = classDepthAfter(c, classDepth); i++ }
                    c == '[' -> i = afterClassOpen(pattern, i).also { classDepth = 1 }
                    pattern.startsWith("(?<=", i) || pattern.startsWith("(?<!", i) -> {
                        val end = groupEnd(pattern, i)
                        val body = pattern.substring(i + 4, end)
                        bodyProblems(body).forEach { out += "look-behind at index $i '${pattern.substring(i, end + 1)}': $it" }
                        i = end + 1
                    }
                    else -> i++
                }
            }
            return out
        }

        /** What ICU cannot bound in a look-behind's [body]. */
        private fun bodyProblems(body: String): List<String> {
            val out = mutableListOf<String>()
            var i = 0
            var classDepth = 0
            var afterQuantifier = false
            while (i < body.length) {
                val c = body[i]
                var quantifier = false
                when {
                    c == '\\' -> i = afterEscape(body, i)
                    classDepth > 0 -> { classDepth = classDepthAfter(c, classDepth); i++ }
                    c == '[' -> i = afterClassOpen(body, i).also { classDepth = 1 }
                    LOOK_AROUND.any { body.startsWith(it, i) } -> {
                        out += "nested look-around '${LOOK_AROUND.first { body.startsWith(it, i) }}'"
                        i += 3
                    }
                    c == '(' && body.startsWith("(?", i) -> i += 2 // group syntax: its `?` is not a quantifier
                    c == '*' -> { out += "unbounded quantifier '*'"; quantifier = true; i++ }
                    c == '+' && !afterQuantifier -> { out += "unbounded quantifier '+'"; quantifier = true; i++ }
                    c == '+' -> i++ // possessive: `?+`, `{2}+`
                    c == '?' -> { quantifier = true; i++ }
                    c == '{' -> {
                        val m = BRACE_QUANTIFIER.matchAt(body, i)
                        if (m != null && m.groupValues[1] == "," && m.groupValues[2].isEmpty()) out += "unbounded quantifier '${m.value}'"
                        quantifier = m != null
                        i = m?.range?.last?.plus(1) ?: (i + 1)
                    }
                    else -> i++
                }
                afterQuantifier = quantifier
            }
            return out
        }

        private val LOOK_AROUND = listOf("(?<=", "(?<!", "(?=", "(?!")
        private val BRACE_QUANTIFIER = Regex("""\{\d+(,?)(\d*)\}""")

        /** Index of the `)` that closes the group opening at [open], or the last index when it is unclosed. */
        private fun groupEnd(pattern: String, open: Int): Int {
            var depth = 0
            var i = open
            var classDepth = 0
            while (i < pattern.length) {
                val c = pattern[i]
                when {
                    c == '\\' -> { i = afterEscape(pattern, i); continue }
                    classDepth > 0 -> classDepth = classDepthAfter(c, classDepth)
                    c == '[' -> { i = afterClassOpen(pattern, i); classDepth = 1; continue }
                    c == '(' -> depth++
                    c == ')' -> if (--depth == 0) return i
                }
                i++
            }
            return pattern.length - 1
        }

        private fun classDepthAfter(c: Char, depth: Int): Int = when (c) {
            '[' -> depth + 1
            ']' -> depth - 1
            else -> depth
        }

        /** Index after a class's `[`: a `]` or `^]` right after it is a literal, not the end. */
        private fun afterClassOpen(pattern: String, at: Int): Int {
            var i = at + 1
            if (pattern.startsWith("^", i)) i++
            if (pattern.startsWith("]", i)) i++
            return i
        }

        /** Index after the escape at [at]: `\p{…}`-style escapes and `\Q…\E` are skipped whole. */
        private fun afterEscape(pattern: String, at: Int): Int {
            val next = pattern.getOrNull(at + 1) ?: return at + 1
            if (next == 'Q') return pattern.indexOf("\\E", at + 2).let { if (it < 0) pattern.length else it + 2 }
            if (next in "pPxN" && pattern.getOrNull(at + 2) == '{') {
                return pattern.indexOf('}', at + 3).let { if (it < 0) pattern.length else it + 1 }
            }
            return at + 2
        }
    }
}
