package com.baba.callvault.guards

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.TemplateText
import com.baba.callvault.utils.safelog.templates.TemplateRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G12-B2 guard 4 (BabApps #484, owner decision A; security R2-M1): an 8-digit value in a typed line is a number the
 * redactor cannot tell from a phone number, and it turns the line into `[PHONE_REDACTED]`, which loses the fact the line
 * was written for. For every LogTemplate and every `{}` in it that CAN hold one, that position is filled with an 8-digit
 * number (the others with a plain word) and the rendered line goes through the REAL report redactor, [AppLogger.redactForReport].
 * A position can hold one when a `SafeLine.of(` call passes it `Arg.ms`, `Arg.bytes`, `Arg.seconds`, `Arg.epochMs`, or an
 * argument this guard cannot classify, or when no call of the template is found; a position that every call fills with a
 * count, code, class, key, flag ... (capped under 8 digits, or text) is "not numeric" and is not tried. A line that
 * comes out with PHONE_REDACTED fails, unless the position sits behind a key or unit the redactor keeps (it then does not
 * come out redacted at all) or is a row in guard-sites/LongNumberSink.tsv (`wire id # position TAB reason`, "not numeric"
 * for a position that only ever takes a word). The ceiling only goes down.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LongNumberSinkGuardTest {

    companion object {
        /** The rows of LongNumberSink.tsv today. Only ever lowered. */
        const val CEILING = 932

        const val PHONE = "[PHONE_REDACTED]"
        const val NUMBER = "12345678"
        private const val FILLER = "word"

        /** Arg factories whose text is never a long number: a capped count, a name, a class, a salted key, a flag, a word. */
        private val NOT_NUMERIC = setOf(
            "count", "seq", "pid", "uid", "port", "errno", "status", "dec", "id", "flag", "code", "cls", "failure", "recording", "host",
            "ssid", "key", "pkg", "mime", "lang", "svcState", "deviceModel", "romBuild", "romDisplay", "digest", "appVersion",
            "usbFunctions", "uri", "process", "threadName", "region", "ourProcess", "apkPath", "skeleton", "systemLine",
            // A nested typed line or list: its own positions are checked as their own templates, so the slot holds no bare number.
            "line", "list",
        )
        private val OF_CALL = Regex("""SafeLine\.of\s*\(""")
        private val FACTORY = Regex("""^Arg\.(\w+)\s*\(""")
        private val WORD_HELPER = Regex("""^CallWords\.word\s*\(""")
        private val ALIAS = Regex("""import\s+[\w.]+\.(\w+Lines)\s+as\s+(\w+)""")
        private val TEMPLATE_REF = Regex("""(?:[\w.]+\.)?(\w+Lines)\.(\w+)""")

        /** True when [arg] (the source of one `SafeLine.of` argument) is a factory call that cannot produce a long number. */
        fun isNotNumeric(arg: String): Boolean =
            FACTORY.find(arg.trim())?.groupValues?.get(1) in NOT_NUMERIC || WORD_HELPER.containsMatchIn(arg.trim())

        private val DEF_VAL = Regex("""(?:val|var)\s+(\w+)\s*(?::\s*Arg)?\s*=\s*Arg\.(\w+)\s*\(""")
        private val DEF_FUN = Regex("""fun\s+(\w+)\s*\([^\n]*?\)\s*:\s*Arg\s*=\s*Arg\.(\w+)\s*\(""")
        private val DEF_VAL_CALL = Regex("""(?:val|var)\s+(\w+)\s*(?::\s*Arg)?\s*=\s*(\w+)\s*[({]""")
        private val CALLEE = Regex("""^(\w+)\s*(?:[({].*)?$""", RegexOption.DOT_MATCHES_ALL)

        /**
         * The names in [code] that only ever hold an Arg of a not-numeric factory: `val x = Arg.code(..)`, `val x = f { }` where
         * `fun f(..): Arg = Arg.code(..)`, and those functions. A name with ANY other definition in the file is left out (risky).
         */
        fun typedNames(code: String): Set<String> {
            val good = mutableSetOf<String>()
            val bad = mutableSetOf<String>()
            fun note(name: String, factory: String) { if (factory in NOT_NUMERIC) good += name else bad += name }
            DEF_FUN.findAll(code).forEach { note(it.groupValues[1], it.groupValues[2]) }
            DEF_VAL.findAll(code).forEach { note(it.groupValues[1], it.groupValues[2]) }
            DEF_VAL_CALL.findAll(code).filter { !it.groupValues[2].startsWith("Arg") }.forEach {
                if (it.groupValues[2] in good) good += it.groupValues[1] else if (DEF_VAL.find(it.value) == null) bad += it.groupValues[1]
            }
            return good - bad
        }

        /** [isNotNumeric], or a bare name / call of a name from [typed] (see [typedNames]). */
        fun isNotNumeric(arg: String, typed: Set<String>): Boolean =
            isNotNumeric(arg) || CALLEE.find(arg.trim())?.groupValues?.get(1)?.let { it in typed } == true

        /** Per template (`AreaLines.NAME`): the positions some call fills with something that can be long. Absent: no call found. */
        fun riskyPositions(sources: List<Pair<String, String>>): Map<String, Set<Int>> {
            val out = HashMap<String, MutableSet<Int>>()
            for ((_, src) in sources) {
                val cl = GuardKit.clean(src)
                val typed = typedNames(cl.code)
                val aliases = ALIAS.findAll(cl.code).associate { it.groupValues[2] to it.groupValues[1] }
                for (m in OF_CALL.findAll(cl.masked)) {
                    val open = m.range.last
                    val close = GuardKit.matching(cl.masked, open).takeIf { it >= 0 } ?: continue
                    val args = topLevelArgs(cl, open, close)
                    // The template argument may be `if (c) AreaLines.A else AreaLines.B`: every template it names takes the arguments.
                    val first = args.firstOrNull()?.trim().orEmpty()
                    val refs = (TEMPLATE_REF.findAll(first).map { it.groupValues[1] to it.groupValues[2] } +
                        aliases.flatMap { (alias, area) -> Regex("""\b$alias\.(\w+)""").findAll(first).map { area to it.groupValues[1] }.toList() }).toList().ifEmpty { continue }
                    for ((area, name) in refs) {
                        val set = out.getOrPut("$area.$name") { mutableSetOf() }
                        args.drop(1).forEachIndexed { i, a -> if (!isNotNumeric(a, typed)) set += i }
                    }
                }
            }
            return out
        }

        private fun topLevelArgs(cl: Cleaned, open: Int, close: Int): List<String> {
            val out = mutableListOf<String>()
            var depth = 0
            var start = open + 1
            for (i in open + 1 until close) {
                when (cl.masked[i]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> depth--
                    ',' -> if (depth == 0) { out += cl.code.substring(start, i); start = i + 1 }
                }
            }
            if (cl.masked.substring(start, close).isNotBlank()) out += cl.code.substring(start, close)
            return out
        }

        /** [text] with its [position]th `{}` (0-based) set to [NUMBER] and every other one to [FILLER]. */
        fun filled(text: String, position: Int): String =
            TemplateText.render(text, List(TemplateText.placeholders(text)) { if (it == position) NUMBER else FILLER })
    }

    private fun redacted(line: String) = AppLogger.redactForReport(line)

    @Test
    fun noPlaceholderTurnsAnEightDigitNumberIntoAPhone() {
        val debug = File(GuardKit.moduleDir, "src/debug/java").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.map { it.name to it.readText() }.toList()
        val risky = riskyPositions(GuardKit.mainSources() + debug)
        assertTrue("the call scan found almost nothing (${risky.size})", risky.size > 300)
        val found = TemplateRegistry.all.flatMap { t ->
            val seen = risky["${(t as Enum<*>).declaringJavaClass.simpleName}.${t.name}"]
            (0 until TemplateText.placeholders(t.text)).filter { seen == null || it in seen }
                .filter { PHONE in redacted(filled(t.text, it)) }
                .map { "${t.wireId}#$it" to "${t.wireId} position $it: \"${t.text}\"" }
        }
        SiteRows.check(
            "LongNumberSink", CEILING, found, { it.length >= 10 }, "a reason (at least 10 characters), e.g. \"not numeric: only ever a word\"",
            "G12-B2: an 8-digit value in this position is redacted as a phone number. Put the number after a key or unit the redactor " +
                "keeps (size=, ... ms, bytes), or give the position a typed kind that cannot hold one, or list it with a reason.",
        )
    }

    @Test
    fun onlyAFactoryThatCannotBeLongIsNotNumeric() {
        listOf("Arg.count(n)", " Arg.code(x)", "Arg.cls(e)", "Arg.key(k)", "Arg.line(l)", "Arg.list(items, sep)").forEach { assertTrue(it, isNotNumeric(it)) }
        listOf("Arg.ms(t)", "Arg.bytes(b)", "Arg.seconds(s)", "Arg.epochMs(e)", "helper(x)", "arg").forEach { assertFalse(it, isNotNumeric(it)) }
        val src = "fun f() { SafeLine.of(AdbLines.A, Arg.count(1), Arg.ms(2), x) ; SafeLine.of(AdbLines.A, Arg.code(c), Arg.ms(2)) }"
        assertEquals(mapOf("AdbLines.A" to setOf(1, 2)), riskyPositions(listOf("s.kt" to src)))
        val cond = "fun f() { SafeLine.of(if (a) AdbLines.A else AdbLines.B, Arg.recording(n), Arg.ms(2)) }"
        assertEquals(mapOf("AdbLines.A" to setOf(1), "AdbLines.B" to setOf(1)), riskyPositions(listOf("s.kt" to cond)))
    }

    @Test
    fun aLocalOrHelperThatOnlyHoldsANotNumericArgIsNotNumeric() {
        val src = "fun f() { val mode = Arg.code(m); val n = Arg.ms(3); val s = tri { x }; SafeLine.of(AdbLines.A, mode, n, s, other, tri { y }, tri(z)) }\n" +
            "private fun tri(read: () -> Boolean): Arg = Arg.code(runCatching { read() })"
        assertEquals(mapOf("AdbLines.A" to setOf(1, 3)), riskyPositions(listOf("s.kt" to src)))
        // An import alias names its template area; a closed word helper is not numeric.
        val aliased = "import a.b.MiscLines as L\nfun f() { SafeLine.of(L.X, Arg.ms(1), CallWords.word(w)) }"
        assertEquals(mapOf("MiscLines.X" to setOf(0)), riskyPositions(listOf("s.kt" to aliased)))
        // A name with a second, numeric definition stays risky.
        val twice = "fun f() { val v = Arg.code(a); SafeLine.of(AdbLines.A, v) }\nfun g() { val v = Arg.ms(a) }"
        assertEquals(mapOf("AdbLines.A" to setOf(0)), riskyPositions(listOf("s.kt" to twice)))
    }

    @Test
    fun theRealRedactorTripsOnABareNumberAndKeepsAKeyedOne() {
        assertTrue(redacted(filled("call from {}", 0)), PHONE in redacted(filled("call from {}", 0)))
        assertFalse(redacted(filled("size={} bytes", 0)), PHONE in redacted(filled("size={} bytes", 0)))
        assertEquals("a {} b {}".let { filled(it, 1) }, "a word b $NUMBER")
    }
}
