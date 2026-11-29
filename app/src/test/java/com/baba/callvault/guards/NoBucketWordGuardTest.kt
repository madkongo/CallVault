package com.baba.callvault.guards

import com.baba.callvault.utils.safelog.templates.TemplateRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B2 guard 2 (BabApps #484, owner decision A): a catch-all bucket tells the reader nothing and hides which value fell in
 * it. Two shapes are banned:
 * - a LogTemplate whose whole text is a bare catch-all (other, unknown, unspecified, unlisted, another reason, "a reason this
 *   list does not hold", ...) with no `{}` for a typed identifier (a class, a count or a salted key) beside it;
 * - an enum constant named OTHER or UNLISTED anywhere in `:app` main. Every one is listed, with no narrowing to enums that
 *   "reach Arg.code": that is a text test, and an inferred type (`Arg.code(token.kind)`) never names the enum, so a narrowing
 *   would let a new catch-all through. A catch-all constant that never reaches a log is a row with that reason.
 * Each site is a row in guard-sites/BucketWords.tsv (`kind TAB where TAB reason`); the row count equals the ceiling, which
 * only goes down.
 */
class NoBucketWordGuardTest {

    companion object {
        /** The rows of BucketWords.tsv today. Only ever lowered. */
        const val CEILING = 43

        private val CATCH_ALL = """other|unknown|unspecified|unlisted|unclassified|not listed|something else|another reason|a reason this list does not hold|a reason not listed"""
        private val BARE = Regex("""^(?:the |an? )?(?:$CATCH_ALL)(?: (?:reason|cause|case|thing|value|source|kind|state|one))?$""", RegexOption.IGNORE_CASE)
        private val BUCKET_CONSTANT = Regex("""(?<![\w.])(OTHER|UNLISTED)(?![\w])""")

        /** True when [text] is only a catch-all word, with no `{}` placeholder to say what it was. `<other>` and `(unknown)` count. */
        fun isBareBucket(text: String): Boolean {
            if ("{}" in text) return false
            val plain = text.replace(Regex("""[<>()\[\]"'.:!]"""), " ").replace(Regex("""\s+"""), " ").trim()
            return BARE.matches(plain)
        }

        /** Enum constants called OTHER or UNLISTED: `EnumName.CONSTANT` and the line. */
        fun bucketConstants(src: String): List<Pair<String, Int>> {
            val cl = GuardKit.clean(src)
            val out = mutableListOf<Pair<String, Int>>()
            for (m in Regex("""\benum\s+class\s+(\w+)[^{;]*\{""").findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open).takeIf { it >= 0 } ?: continue
                val top = topLevelEntries(cl.masked, open, close)
                for (c in BUCKET_CONSTANT.findAll(top.first)) out += "${m.groupValues[1]}.${c.groupValues[1]}" to cl.lineOf(open + top.second + c.range.first)
            }
            return out
        }

        /** The enum body's entries (to the first `;` at depth 0) with every nested bracket's content blanked; and the start offset. */
        private fun topLevelEntries(masked: String, open: Int, close: Int): Pair<String, Int> {
            val sb = StringBuilder()
            var depth = 0
            for (i in open + 1 until close) {
                val c = masked[i]
                if (c == ';' && depth == 0) break
                when (c) {
                    '(', '{', '[' -> { depth++; sb.append(' ') }
                    ')', '}', ']' -> { depth--; sb.append(' ') }
                    else -> sb.append(if (depth > 0 && c != '\n') ' ' else c)
                }
            }
            return sb.toString() to 1
        }

        fun found(): List<Pair<String, String>> {
            val templates = TemplateRegistry.all.filter { isBareBucket(it.text) }
                .map { "template\t${it.wireId}" to "template ${it.wireId}: \"${it.text}\"" }
            val constants = GuardKit.mainSources().flatMap { (p, s) ->
                bucketConstants(s).map { (c, line) -> "enum\t$p\t$c" to "$p:$line: enum constant $c" }
            }
            return templates + constants
        }
    }

    @Test
    fun noBareCatchAllTemplateAndNoBucketConstant() {
        val found = found()
        assertTrue("the template scan found almost nothing", TemplateRegistry.all.size > 500)
        SiteRows.check(
            "BucketWords", CEILING, found, { it.length >= 10 }, "a reason (at least 10 characters)",
            "G12-B2: a catch-all bucket (other, unknown, unspecified, unlisted, another reason ...) hides what fell into it. " +
                "Put a typed identifier ({} with a class, count or salted key) in the template, or name the real cases; " +
                "or add a row with the reason it cannot be.",
        )
    }

    @Test
    fun theBucketShapesTrip() {
        listOf("other", "<other>", "unknown", "unspecified", "Unlisted", "another reason", "a reason this list does not hold", "(unknown)")
            .forEach { assertTrue(it, isBareBucket(it)) }
        listOf("other {}", "unknown: {}", "refused a call from another app (unknown method) x{}", "the other side hung up", "no other recorder processes to clear", "unknown (no answer)")
            .forEach { assertFalse(it, isBareBucket(it)) }
    }

    @Test
    fun anEnumConstantNamedOtherOrUnlistedTrips() {
        val sample = "enum class Why { A, OTHER }\nenum class W2(val x: Int) {\n  UNLISTED(1),\n  B(2);\n  fun f() = OTHER\n}\nenum class Ok { A, B }\n// enum class C { OTHER }\n"
        assertEquals(listOf("Why.OTHER", "W2.UNLISTED"), bucketConstants(sample).map { it.first })
        // no narrowing: an enum no file names next to Arg.code( is still listed
        val sites = bucketConstants("enum class Quiet { A, OTHER }").map { "enum\tq.kt\t${it.first}" to "q.kt" }
        assertTrue(SiteRows.problems("B", emptyList(), 0, sites, { true }, "x").any { it.startsWith("NEW site") })
    }
}
