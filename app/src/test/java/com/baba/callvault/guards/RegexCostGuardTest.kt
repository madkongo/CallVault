package com.baba.callvault.guards

import com.baba.callvault.utils.RegexSourceScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B0 (design W3-G12 §3.8 step 5; security R3-1, R4-5; checklist Q33): every regex in the app is linear by
 * construction, or is in the ratchet baseline with a reason. Android's regex is ICU, which copies the input and never
 * calls back, so no time budget can stop a backtracking pattern on a phone: the shape must be safe.
 *
 * Rejected, on each pattern as the engine receives it ([RegexSourceScanner.wholePatterns]: `+`-joined pieces and
 * `$CONSTANT` templates resolved, from the same file or the referenced object):
 * - a nested quantifier: a group with an unbounded quantifier (`*`, `+`, `{m,}`) holding another unbounded one, `(a+)+`;
 * - an unbounded quantifier on an element whose characters overlap the next element's, `\s*\s*`, `.*.*`, `\d+\d`;
 * - a bound over [MAX_BOUND], `{0,100}`;
 * - a template piece the scanner could not resolve (it cannot be checked).
 * The new redactor rules (Redaction.kt) are hand-loop scanners and have no regex at all.
 */
class RegexCostGuardTest {

    @Test
    fun noRegexCanBacktrackBeyondLinear() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val sources = root.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
            .sortedBy { it.path }
            .associate { it.relativeTo(root).path to it.readText() }
        val found = RegexSourceScanner(sources, UNRESOLVED).wholePatterns()
        assertTrue("the scanner found almost nothing (${found.size})", found.size > 50)
        val hits = found.flatMap { f -> costProblems(f.pattern).map { f.path.removePrefix(PACKAGE_DIR) to Hit(f.line, it) } }
            .groupBy({ it.first }, { it.second })
        GuardKit.ratchet(
            BASELINE,
            "A regex that is not linear by construction: a nested or overlapping unbounded quantifier, a bound over $MAX_BOUND, or an unresolved piece.",
            hits,
            "Write a hand-loop scanner (see Redaction.kt), or make the quantifier bounded and disjoint from its neighbour.",
        )
    }

    @Test
    fun eachRejectedShapeTrips() {
        listOf("(a+)+", "(\\s*)*", "(?:x{2,})+b", "\\s*\\s*", ".*.*", "\\d+\\d", "a{0,100}", "[a-z]+[a-c]", "(?:ab|c+)*")
            .forEach { assertTrue(it, costProblems(it).isNotEmpty()) }
        assertTrue(costProblems("x${UNRESOLVED}y").any { "unresolved" in it })
    }

    @Test
    fun linearShapesPass() {
        listOf(
            "\\d+", "[a-z]+\\d", "\\d{3,4}[-.\\s/_]{0,3}\\d{3,4}", "(?:ab)+", "a*b*", "\\s*=\\s*[^\\s]+", "(?<!\\d)\\d{1,64}(?!\\d)",
            "[A-Za-z0-9-]{1,63}\\.local", "(?:\\+?\\d{1,3}[-.\\s/_]{0,3})?", "x(?=\\d+)\\d", "[^\\s\"']+\"",
        ).forEach { assertEquals(it, emptyList<String>(), costProblems(it)) }
    }

    @Test
    fun aComposedPatternIsCheckedWhole() {
        val src = "object P {\n  const val A = \"\\\\d+\"\n  val R = Regex(\"x\" + \"\$A\" + \"\\\\d\")\n}"
        val found = RegexSourceScanner(mapOf("P.kt" to src), UNRESOLVED).wholePatterns()
        assertTrue(found.toString(), found.any { costProblems(it.pattern).isNotEmpty() })
    }

    companion object {
        private const val BASELINE = "RegexCost"
        private const val PACKAGE_DIR = "com/baba/callvault/"
        private const val MAX_BOUND = 64
        const val UNRESOLVED = "\u0001UNRESOLVED\u0001"

        fun costProblems(pattern: String): List<String> {
            if (pattern.contains(UNRESOLVED)) return listOf("unresolved template piece: cannot be checked")
            return runCatching { Parser(pattern).problems() }.getOrElse { listOf("could not parse: ${it.message}") }
        }
    }

    /** A characters-only model of a regex: enough to see quantifier shapes, not to match. */
    private class Parser(private val p: String) {
        private var i = 0
        private val problems = mutableListOf<String>()

        /** One element: the characters it can consume (null = zero-width), whether it holds an unbounded quantifier. */
        private class Item(val chars: CharSetApprox?, var max: Int, val holdsUnbounded: Boolean)

        fun problems(): List<String> {
            alternatives()
            return problems.distinct()
        }

        /** Parses `a|b|…` up to a `)` or the end; returns (union of chars, holds an unbounded quantifier). */
        private fun alternatives(): Item {
            var chars = CharSetApprox.NONE
            var unbounded = false
            while (true) {
                val seq = sequence()
                seq.forEach { chars = chars.union(it.chars ?: CharSetApprox.NONE); unbounded = unbounded || it.holdsUnbounded }
                checkOverlap(seq)
                if (i < p.length && p[i] == '|') { i++; continue }
                break
            }
            return Item(chars, 1, unbounded)
        }

        private fun checkOverlap(seq: List<Item>) {
            val real = seq.filter { it.chars != null }
            real.zipWithNext().forEach { (a, b) ->
                if (a.max == INF && a.chars!!.overlaps(b.chars!!)) problems += "overlapping quantifier: an unbounded element followed by one that can match the same character"
            }
        }

        private fun sequence(): List<Item> {
            val out = mutableListOf<Item>()
            while (i < p.length && p[i] != '|' && p[i] != ')') {
                val atom = atom() ?: continue
                val (min, max) = quantifier()
                if (max != 1 || min != 1) {
                    if (max != INF && max > MAX_BOUND) problems += "bound {..,$max} over $MAX_BOUND"
                    if (max == INF && atom.holdsUnbounded) problems += "nested quantifier: an unbounded group holding an unbounded quantifier"
                    if (atom.chars == null) { out += atom; continue }
                    out += Item(atom.chars, max, atom.holdsUnbounded || max == INF)
                } else {
                    out += atom
                }
            }
            return out
        }

        /** The next atom, or null for a zero-width flag group that produces nothing. */
        private fun atom(): Item? {
            val c = p[i]
            return when {
                c == '(' -> group()
                c == '[' -> Item(charClass(), 1, false)
                c == '.' -> { i++; Item(CharSetApprox.ANY, 1, false) }
                c == '^' || c == '$' -> { i++; Item(null, 1, false) }
                c == '\\' -> escape()
                else -> { i++; Item(CharSetApprox.of(c), 1, false) }
            }
        }

        private fun group(): Item? {
            i++ // (
            var zeroWidth = false
            if (p.startsWith("?", i)) {
                when {
                    p.startsWith("?=", i) || p.startsWith("?!", i) -> { zeroWidth = true; i += 2 }
                    p.startsWith("?<=", i) || p.startsWith("?<!", i) -> { zeroWidth = true; i += 3 }
                    p.startsWith("?<", i) -> i = p.indexOf('>', i) + 1
                    p.startsWith("?:", i) || p.startsWith("?>", i) -> i += 2
                    else -> {
                        // Inline flags: (?i) is zero-width, (?i:…) is a group.
                        var j = i + 1
                        while (j < p.length && (p[j].isLetter() || p[j] == '-')) j++
                        if (j < p.length && p[j] == ')') { i = j + 1; return null }
                        i = j + 1
                    }
                }
            }
            val inner = alternatives()
            if (i < p.length && p[i] == ')') i++
            return if (zeroWidth) Item(null, 1, false) else inner
        }

        private fun escape(): Item {
            val n = p.getOrElse(i + 1) { '\\' }
            i += 2
            return when (n) {
                'd' -> Item(CharSetApprox.DIGIT, 1, false)
                'D' -> Item(CharSetApprox.DIGIT.not(), 1, false)
                'w' -> Item(CharSetApprox.WORD, 1, false)
                'W' -> Item(CharSetApprox.WORD.not(), 1, false)
                's' -> Item(CharSetApprox.SPACE, 1, false)
                'S' -> Item(CharSetApprox.SPACE.not(), 1, false)
                'b', 'B', 'A', 'z', 'Z', 'G' -> Item(null, 1, false)
                'p', 'P' -> { skipProperty(); Item(CharSetApprox.ANY, 1, false) }
                'Q' -> { val end = p.indexOf("\\E", i).let { if (it < 0) p.length else it }; val lit = p.substring(i, end); i = minOf(p.length, end + 2); Item(lit.firstOrNull()?.let { CharSetApprox.of(it) } ?: CharSetApprox.NONE, 1, false) }
                'u' -> { val cp = p.substring(i, minOf(p.length, i + 4)).toIntOrNull(16) ?: 0; i += 4; Item(CharSetApprox.of(cp.toChar()), 1, false) }
                'x' -> { val cp = p.substring(i, minOf(p.length, i + 2)).toIntOrNull(16) ?: 0; i += 2; Item(CharSetApprox.of(cp.toChar()), 1, false) }
                'n' -> Item(CharSetApprox.of('\n'), 1, false)
                'r' -> Item(CharSetApprox.of('\r'), 1, false)
                't' -> Item(CharSetApprox.of('\t'), 1, false)
                else -> if (n.isDigit()) Item(CharSetApprox.ANY, 1, false) else Item(CharSetApprox.of(n), 1, false)
            }
        }

        private fun skipProperty() {
            if (i < p.length && p[i] == '{') i = p.indexOf('}', i) + 1 else i++
        }

        private fun charClass(): CharSetApprox {
            i++ // [
            val negate = i < p.length && p[i] == '^'
            if (negate) i++
            var set = CharSetApprox.NONE
            var first = true
            while (i < p.length && (p[i] != ']' || first)) {
                first = false
                val (lo, single) = classChar()
                if (single != null) { set = set.union(single); continue }
                if (i + 1 < p.length && p[i] == '-' && p[i + 1] != ']') {
                    i++
                    val (hi, _) = classChar()
                    set = set.union(CharSetApprox.range(lo, hi))
                } else {
                    set = set.union(CharSetApprox.of(lo))
                }
            }
            i++ // ]
            return if (negate) set.not() else set
        }

        /** One class member: a plain character, or a whole set for `\d`-like escapes and nested classes. */
        private fun classChar(): Pair<Char, CharSetApprox?> {
            val c = p[i]
            if (c == '[') return ' ' to charClass()
            if (c != '\\') { i++; return c to null }
            val n = p.getOrElse(i + 1) { '\\' }
            i += 2
            return when (n) {
                'd' -> ' ' to CharSetApprox.DIGIT
                'D' -> ' ' to CharSetApprox.DIGIT.not()
                'w' -> ' ' to CharSetApprox.WORD
                'W' -> ' ' to CharSetApprox.WORD.not()
                's' -> ' ' to CharSetApprox.SPACE
                'S' -> ' ' to CharSetApprox.SPACE.not()
                'p', 'P' -> { skipProperty(); ' ' to CharSetApprox.ANY }
                'n' -> '\n' to null
                'r' -> '\r' to null
                't' -> '\t' to null
                'u' -> { val cp = p.substring(i, minOf(p.length, i + 4)).toIntOrNull(16) ?: 0; i += 4; cp.toChar() to null }
                else -> n to null
            }
        }

        /** (min, max) of the quantifier at [i], (1, 1) when there is none; a lazy or possessive mark is skipped. */
        private fun quantifier(): Pair<Int, Int> {
            if (i >= p.length) return 1 to 1
            val q = when (p[i]) {
                '*' -> { i++; 0 to INF }
                '+' -> { i++; 1 to INF }
                '?' -> { i++; 0 to 1 }
                '{' -> {
                    val end = p.indexOf('}', i)
                    val body = if (end > i) p.substring(i + 1, end) else ""
                    val m = Regex("""(\d+)(,(\d*))?""").matchEntire(body)
                    if (m == null) return 1 to 1
                    i = end + 1
                    val min = m.groupValues[1].toInt()
                    val max = when {
                        m.groupValues[2].isEmpty() -> min
                        m.groupValues[3].isEmpty() -> INF
                        else -> m.groupValues[3].toInt()
                    }
                    min to max
                }
                else -> return 1 to 1
            }
            if (i < p.length && (p[i] == '?' || p[i] == '+')) i++
            return q
        }

        companion object {
            const val INF = Int.MAX_VALUE
        }
    }

    /** A set of characters, modelled on a sample alphabet: ASCII plus a few non-ASCII stand-ins. */
    private class CharSetApprox(val bits: java.util.BitSet) {
        fun union(o: CharSetApprox) = CharSetApprox((bits.clone() as java.util.BitSet).apply { or(o.bits) })
        fun not() = CharSetApprox((bits.clone() as java.util.BitSet).apply { flip(0, SAMPLE.size) })
        fun overlaps(o: CharSetApprox) = bits.intersects(o.bits)

        companion object {
            /** ASCII, then: Latin-1 letter, Hebrew letter, Arabic-Indic digit, NBSP, line separator, private use. */
            val SAMPLE: List<Char> = (0..127).map { it.toChar() } + listOf('é', 'א', '٠', ' ', ' ', '')

            private fun where(test: (Char) -> Boolean) = CharSetApprox(java.util.BitSet().apply { SAMPLE.forEachIndexed { k, c -> if (test(c)) set(k) } })

            val NONE = where { false }
            val ANY = where { it != '\n' }
            val DIGIT = where { it.isDigit() }
            val WORD = where { it.isLetterOrDigit() || it == '_' }
            val SPACE = where { it.isWhitespace() || it == ' ' }

            /** Case-insensitive on purpose: a flag may apply, and over-reporting only costs a baseline line. */
            fun of(c: Char) = where { it == c || it.lowercaseChar() == c.lowercaseChar() }
            fun range(lo: Char, hi: Char) = where { it in lo..hi || it.lowercaseChar() in lo..hi || it.uppercaseChar() in lo..hi }
        }
    }
}
