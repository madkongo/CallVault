/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B0 (design §3.8 step 6; security R2-1, R3; brief correction 3): the keys a withheld line may print come from a
 * CHECKED-IN Kotlin object, [KnownLogKeys], so the recorder process (no Context, no resources) can use it. This test
 * regenerates the list from the sources and fails on any difference, so it cannot go stale silently.
 *
 * Source of the keys: every string literal in a main source file that writes a log line (it names AppLogger or one of
 * the always-on writers), so a key built in a helper (`CallEndLog.catalogStart`) counts too. A key is
 * `[a-z][a-z0-9_]{0,31}` right before `=`, not after an identifier character or a `$` template (an interpolated key is
 * never admitted). Security R3: a key shorter than 3 characters or holding a digit is not admitted either.
 *
 * To regenerate after adding a key: run this test, then copy build/known-log-keys/KnownLogKeys.kt over
 * app/src/main/java/com/baba/callvault/utils/KnownLogKeys.kt (the failure message says the same).
 */
class KnownLogKeysTest {

    @Test
    fun theCheckedInListEqualsTheOneRegeneratedFromTheSources() {
        val generated = Generator.keys(mainSources())
        assertTrue("the scan found almost no keys; is it still reading the sources? (${generated.size})", generated.size > 50)
        val checkedIn = KnownLogKeys.ALL
        if (checkedIn != generated) {
            val out = File(moduleDir(), "build/known-log-keys/KnownLogKeys.kt")
            out.parentFile.mkdirs()
            out.writeText(Generator.render(generated))
            val missing = (generated - checkedIn).sorted()
            val extra = (checkedIn - generated).sorted()
            throw AssertionError(
                "KnownLogKeys.kt is stale. Missing: $missing. No longer used: $extra.\n" +
                    "Copy ${out.path} over app/src/main/java/com/baba/callvault/utils/KnownLogKeys.kt.",
            )
        }
    }

    @Test
    fun noAdmittedKeyIsShortOrHoldsADigit() {
        val bad = KnownLogKeys.ALL.filter { it.length < 3 || it.any(Char::isDigit) || it.length > 32 || !it[0].isLetter() }
        assertEquals(emptyList<String>(), bad)
    }

    @Test
    fun theGeneratorSkipsInterpolatedAndShortKeys() {
        val src = """
            object X { fun f() { AppLogger.i(TAG, "size=${'$'}a ${'$'}name=1 ${'$'}{x}y=2 id=3 key1=4 elapsed_ms=5 zz=6") } }
        """.trimIndent()
        assertEquals(setOf("size", "elapsed_ms"), Generator.keys(listOf(src)))
        assertEquals(emptySet<String>(), Generator.keys(listOf("object Y { val s = \"size=1\" }")))
    }

    /** G12-B2 (#484, §8): a typed line's file and a template file are read too. */
    @Test
    fun theGeneratorReadsTypedLinesAndTemplates() {
        assertEquals(setOf("elapsed"), Generator.keys(listOf("object Z { fun f() = SetupLog.i(T, x); val s = \"elapsed=1\" }")))
        val template = "enum class XLines(override val text: String) : LogTemplate {\n    A_B(\"size={} bytes\"),\n}"
        assertEquals(setOf("size"), Generator.keys(listOf(template)))
    }

    @Test
    fun aPrivateKeyIsNeverKnown() {
        listOf("0544557278", "Dana", "dana_cohen_phone").forEach { assertTrue(it, it !in KnownLogKeys.ALL) }
    }

    object Generator {
        // G12-B2 (BabApps #484, design W3-G12B2 §8, M4): a file that writes typed lines names SafeLine, SetupLog or SafeWire,
        // and the always-on templates live in their own package; both are read, so a moved line keeps its keys.
        // G12-A1 round 2 (L8): also a file that builds a line for an always-on sink: the decision line and route builders, and
        // the writer's own header and marker lines.
        private val WRITER = Regex("""\b(?:AppLogger|CallEndLog|UsbDebuggingEvents|TransportTimeline|SetupJournal|DriveCopyJournal|CrashJournal|Safe(?:Line|Wire)|SetupLog|CallDecisionJournal|CarrierDecision|RouteRead|AlwaysOnWriter)\b""")
        private val TEMPLATE_FILE = Regex("""^enum class \w+Lines\(override val text: String\) : LogTemplate \{$""", RegexOption.MULTILINE)

        /** A key: lower case first, then letters, digits or `_`; camelCase keys (`callAt`, `fromAnswer`) since G12-A1 round 2 (L8). */
        private val KEY = Regex("""[a-z][A-Za-z0-9_]{0,31}""")

        fun keys(sources: List<String>): Set<String> = sources.filter { WRITER.containsMatchIn(it) || TEMPLATE_FILE.containsMatchIn(it) }
            .flatMap { literals(it) }
            .flatMap { keysIn(it) }
            .filter { it.length >= 3 && it.none(Char::isDigit) }
            .toSortedSet()

        /** `key=` in a literal body whose templates were replaced by [TEMPLATE]. */
        private fun keysIn(body: String): List<String> {
            val out = mutableListOf<String>()
            var i = body.indexOf('=')
            while (i >= 0) {
                var start = i
                while (start > 0 && (body[start - 1].isLetterOrDigit() || body[start - 1] == '_')) start--
                val before = if (start > 0) body[start - 1] else ' '
                val key = body.substring(start, i)
                val doubled = i + 1 < body.length && body[i + 1] == '='
                if (before != TEMPLATE && before != '$' && !doubled && KEY.matches(key)) out += key
                i = body.indexOf('=', i + 1)
            }
            return out
        }

        private const val TEMPLATE = '\u0000'

        /** Every string literal body in [src], comments skipped, `${…}` and `$name` templates replaced by [TEMPLATE]. */
        fun literals(src: String): List<String> {
            val out = mutableListOf<String>()
            var i = 0
            while (i < src.length) {
                when {
                    src.startsWith("//", i) -> i = src.indexOf('\n', i).let { if (it < 0) src.length else it }
                    src.startsWith("/*", i) -> i = src.indexOf("*/", i + 2).let { if (it < 0) src.length else it + 2 }
                    src.startsWith("\"\"\"", i) -> i = readLiteral(src, i + 3, raw = true, out)
                    src[i] == '"' -> i = readLiteral(src, i + 1, raw = false, out)
                    src[i] == '\'' -> i = skipChar(src, i)
                    else -> i++
                }
            }
            return out
        }

        private fun skipChar(src: String, at: Int): Int {
            val end = if (src.getOrNull(at + 1) == '\\') src.indexOf('\'', at + 3) else src.indexOf('\'', at + 2)
            return if (end in (at + 1)..(at + 8)) end + 1 else at + 1
        }

        private fun readLiteral(src: String, from: Int, raw: Boolean, out: MutableList<String>): Int {
            val body = StringBuilder()
            var i = from
            while (i < src.length) {
                when {
                    raw && src.startsWith("\"\"\"", i) -> { out += body.toString(); return i + 3 }
                    !raw && src[i] == '"' -> { out += body.toString(); return i + 1 }
                    !raw && src[i] == '\\' -> { body.append(src.getOrElse(i + 1) { ' ' }); i += 2 }
                    src.startsWith("\${", i) -> {
                        // A template: nested literals inside it are read as literals of their own.
                        var depth = 0
                        var j = i + 1
                        while (j < src.length) {
                            when (src[j]) {
                                '{' -> depth++
                                '}' -> if (--depth == 0) break
                                '"' -> j = readLiteral(src, j + 1, raw = false, out) - 1
                            }
                            j++
                        }
                        body.append(TEMPLATE)
                        i = j + 1
                    }
                    src[i] == '$' && src.getOrNull(i + 1)?.let { it.isLetter() || it == '_' } == true -> {
                        var j = i + 1
                        while (j < src.length && (src[j].isLetterOrDigit() || src[j] == '_')) j++
                        body.append(TEMPLATE)
                        i = j
                    }
                    else -> { body.append(src[i]); i++ }
                }
            }
            out += body.toString()
            return i
        }

        fun render(keys: Set<String>): String = buildString {
            append(File(moduleDir(), "src/main/java/com/baba/callvault/utils/Redaction.kt").readLines().take(8).joinToString("\n"))
            append("\n\npackage com.baba.callvault.utils\n\n")
            append("/**\n * GENERATED by KnownLogKeysTest from the log templates in app/src/main; do not edit by hand.\n")
            append(" * The only keys a withheld line may print (Redaction, design W3-G12 §3.8 step 6); anything else is `<key>`.\n */\n")
            append("internal object KnownLogKeys {\n    val ALL: Set<String> = hashSetOf(\n")
            keys.sorted().forEach { append("        \"").append(it).append("\",\n") }
            append("    )\n}\n")
        }
    }

}

private fun moduleDir(): File = listOf(File("."), File("app")).first { File(it, "src/main/java").isDirectory }

private fun mainSources(): List<String> = File(moduleDir(), "src/main/java").walkTopDown()
    .filter { it.isFile && it.name.endsWith(".kt") && it.name != "KnownLogKeys.kt" }
    .sortedBy { it.path }
    .map { it.readText() }
    .toList()
