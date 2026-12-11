package com.baba.callvault.utils.safelog

import com.baba.callvault.guards.GuardKit
import com.baba.callvault.utils.safelog.templates.LogTemplate
import com.baba.callvault.utils.safelog.templates.TemplateRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B2 F0a (BabApps #484, design W3-G12B2 §6.1 item 1): the template guards.
 * - TemplateGrammar: every line of every file in `utils/safelog/templates/` matches one allowed form, in order, so every
 *   enum constructor argument is a string literal with no `$` and no runtime value; LogTemplate.kt is fixed text plus
 *   one registry line per area.
 * - TemplateKinds: only enums declared in `templates/` implement LogTemplate; no other file declares that package.
 * - TemplateRegistry: the registry's list equals the enums found; wire ids and areas are unique.
 * - CatalogueSize: at most 400 entries and 800 lines per file.
 * Each rule has a mutation sample that must trip it.
 */
class TemplateGuardsTest {

    private val templatesDir = File(GuardKit.mainRoot, "utils/safelog/templates")
    private val header = File(GuardKit.mainRoot, "utils/SaltedKey.kt").readLines().take(HEADER_LINES)

    private fun areaFiles(): List<File> = templatesDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".kt") && it.name != "LogTemplate.kt" }
        .sortedBy { it.name }

    // ---- TemplateGrammar ----

    @Test
    fun everyTemplateFileMatchesTheGrammar() {
        val files = areaFiles()
        assertTrue("no area files found in $templatesDir", files.size >= 14)
        val problems = files.flatMap { f -> Grammar.problems(f.nameWithoutExtension, f.readText(), header).map { "${f.name}: $it" } }
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun logTemplateKtIsTheFixedTextWithOneRegistryLinePerArea() {
        val actual = File(templatesDir, "LogTemplate.kt").readText()
        val expected = Grammar.logTemplateKt(header, areaFiles().map { it.nameWithoutExtension })
        assertEquals(Grammar.sortRegistry(expected), Grammar.sortRegistry(actual))
    }

    @Test
    fun grammarMutationSamplesTrip() {
        fun file(vararg entries: String, tail: String = "    ;\n    override val area get() = \"ADB\"\n}\n") =
            header.joinToString("\n") + "\n\npackage com.baba.callvault.utils.safelog.templates\n\n" +
                "enum class AdbLines(override val text: String) : LogTemplate {\n" + entries.joinToString("") { "$it\n" } + tail
        assertEquals(emptyList<String>(), Grammar.problems("AdbLines", file("    GOOD_ONE(\"fine {} line\\t\\\"q\\\"\"),"), header))
        val samples = mapOf(
            "dollar" to file("    BAD_ONE(\"value \$x\"),"),
            "dollar brace" to file("    BAD_ONE(\"value \${name}\"),"),
            "non-literal" to file("    BAD_ONE(name),"),
            "concatenation" to file("    BAD_ONE(\"a\" + name),"),
            "function" to file("    GOOD_ONE(\"x\"),", tail = "    ;\n    fun text2() = \"x\"\n    override val area get() = \"ADB\"\n}\n"),
            "entry after the section" to file("    GOOD_ONE(\"x\"),", tail = "    ;\n    LATE_ONE(\"y\"),\n    override val area get() = \"ADB\"\n}\n"),
            "wrong prefix" to file("     GOOD_ONE(\"x\"),"),
            "lower-case name" to file("    bad_one(\"x\"),"),
            "raw string" to file("    BAD_ONE(\"\"\"x\"\"\"),"),
            "bad escape" to file("    BAD_ONE(\"\\u0041\"),"),
            "an init block" to file("    GOOD_ONE(\"x\"),", tail = "    ;\n    init { }\n    override val area get() = \"ADB\"\n}\n"),
            "wrong class line" to file("    GOOD_ONE(\"x\"),").replace("(override val text: String) : LogTemplate {", "(override val text: String = f()) : LogTemplate {"),
            "a second class" to file("    GOOD_ONE(\"x\"),") + "class Other\n",
            "wrong enum name" to file("    GOOD_ONE(\"x\"),").replace("enum class AdbLines", "enum class OtherLines"),
            "an import" to file("    GOOD_ONE(\"x\"),").replace("package com.baba.callvault.utils.safelog.templates\n", "package com.baba.callvault.utils.safelog.templates\n\nimport java.io.File\n"),
        )
        for ((what, text) in samples) assertTrue("the grammar missed: $what", Grammar.problems("AdbLines", text, header).isNotEmpty())
    }

    // ---- TemplateKinds ----

    @Test
    fun onlyEnumsInTheTemplatesPackageImplementLogTemplate() {
        val sources = GuardKit.mainSources().map { (p, s) -> "main/$p" to s } + GuardKit.testSources().map { (p, s) -> "test/$p" to s }
        val problems = sources.flatMap { (path, src) -> Kinds.problems(path, src) }
        assertEquals(emptyList<String>(), problems)
        for (f in areaFiles()) {
            val cls = Class.forName("com.baba.callvault.utils.safelog.templates.${f.nameWithoutExtension}")
            assertTrue("${cls.name} is not an enum", cls.isEnum)
            assertTrue("${cls.name} does not implement LogTemplate", LogTemplate::class.java.isAssignableFrom(cls))
        }
    }

    @Test
    fun kindsMutationSamplesTrip() {
        assertEquals(1, Kinds.problems("main/utils/safelog/Fake.kt", "package com.baba.callvault.utils.safelog\nclass Fake(override val text: String) : LogTemplate").size)
        assertEquals(1, Kinds.problems("main/other/Fake.kt", "object Fake : Base(), LogTemplate {}").size)
        assertEquals(1, Kinds.problems("test/x/Y.kt", "package com.baba.callvault.utils.safelog.templates\nclass Y").size)
        assertEquals(1, Kinds.problems("main/utils/safelog/templates/Z.kt", "class Z : LogTemplate").size)
        assertEquals(0, Kinds.problems("main/utils/safelog/templates/AdbLines.kt", "enum class AdbLines(override val text: String) : LogTemplate {").size)
        assertEquals(0, Kinds.problems("main/utils/safelog/SafeLog.kt", "class SafeLine private constructor(val template: LogTemplate, x: Int)").size)
    }

    // ---- TemplateRegistry ----

    @Test
    fun theRegistryListsExactlyTheAreaEnums() {
        val found = areaFiles().map { "com.baba.callvault.utils.safelog.templates.${it.nameWithoutExtension}" }.toSet()
        assertEquals(found, TemplateRegistry.AREAS.map { it.name }.toSet())
        assertEquals(TemplateRegistry.AREAS.size, TemplateRegistry.AREAS.toSet().size)
        val all = TemplateRegistry.all
        assertEquals("wire ids must be unique", all.size, all.map { it.wireId }.toSet().size)
        val areas = TemplateRegistry.AREAS.map { cls -> areaOf(cls) }
        assertEquals("areas must be unique: $areas", areas.size, areas.toSet().size)
        all.forEach { assertEquals("${it.area}.${it.name}", it.wireId) }
    }

    /** An empty enum has no constant to ask, so the area is read from its file (the grammar fixes its form). */
    private fun areaOf(cls: Class<*>): String = File(templatesDir, "${cls.simpleName}.kt").readLines()
        .first { it.startsWith("    override val area get() = ") }.substringAfter("= \"").removeSuffix("\"")

    // ---- CatalogueSize ----

    @Test
    fun noTemplateFileIsTooBig() {
        val big = areaFiles().filter { f -> f.readLines().size > MAX_LINES || f.readLines().count { Grammar.ENTRY.matches(it) } > MAX_ENTRIES }
        assertEquals(emptyList<File>(), big)
        assertTrue(Grammar.tooBig(List(MAX_ENTRIES + 1) { "    E_$it(\"x\")," }))
    }

    object Grammar {
        val ENTRY = Regex("""^    [A-Z][A-Z0-9_]{2,80}\("(?:[^"\\$\n]|\\[\\"tn])*"\),$""")
        private val CLASS_LINE = Regex("""^enum class ([A-Z][A-Za-z]{1,40}Lines)\(override val text: String\) : LogTemplate \{$""")
        private val AREA_LINE = Regex("""^    override val area get\(\) = "([A-Z][A-Z_]{1,20})"$""")
        private const val PACKAGE = "package com.baba.callvault.utils.safelog.templates"

        fun tooBig(lines: List<String>) = lines.size > MAX_LINES || lines.count { ENTRY.matches(it) } > MAX_ENTRIES

        /** Every problem of an area file, as a state machine: header, blank, package, blank, class, entries, `;`, area, `}`. */
        fun problems(enumName: String, text: String, header: List<String>): List<String> {
            val lines = text.removeSuffix("\n").split("\n")
            val out = mutableListOf<String>()
            if (lines.take(header.size) != header) out += "the licence header is not the fixed one"
            var i = header.size
            fun expect(ok: Boolean, what: String) { if (!ok) out += "line ${i + 1} ('${lines.getOrNull(i)}'): expected $what"; i++ }
            expect(lines.getOrNull(i) == "", "a blank line")
            expect(lines.getOrNull(i) == PACKAGE, "the package line")
            expect(lines.getOrNull(i) == "", "a blank line")
            val cls = CLASS_LINE.matchEntire(lines.getOrNull(i).orEmpty())
            expect(cls != null && cls.groupValues[1] == enumName, "enum class $enumName(override val text: String) : LogTemplate {")
            while (i < lines.size && lines[i] != "    ;") {
                expect(ENTRY.matches(lines[i]), "an entry NAME(\"literal\"),")
            }
            expect(lines.getOrNull(i) == "    ;", "    ;")
            expect(AREA_LINE.matches(lines.getOrNull(i).orEmpty()), "    override val area get() = \"AREA\"")
            expect(lines.getOrNull(i) == "}", "}")
            if (i < lines.size) out += "line ${i + 1}: nothing may follow the enum"
            return out
        }

        fun logTemplateKt(header: List<String>, areas: List<String>): String = header.joinToString("\n") + "\n" + """
            |
            |package com.baba.callvault.utils.safelog.templates
            |
            |/**
            | * An always-on line's fixed text (BabApps #484, design W3-G12B2 §1.1). Only the area enums in this package implement it:
            | * an enum's constructor is private, so no code can make a template at runtime, and TemplateGrammarTest holds every line
            | * of every file here to a grammar in which a constructor argument can only be a string literal. `{}` is a placeholder.
            | */
            |sealed interface LogTemplate {
            |    val text: String
            |    val area: String
            |    val name: String
            |    val wireId: String get() = "${'$'}area.${'$'}name"
            |}
            |
            |/**
            | * Every area enum, as a fixed list (TemplateRegistryTest holds it equal to the enums in this package), and every template
            | * by its wire id (`AREA.NAME`), built on first use. A class literal does not initialise its enum, so the first log line
            | * loads only its own area.
            | */
            |object TemplateRegistry {
            |    val AREAS: List<Class<out LogTemplate>> = listOf(
            |""".trimMargin() + areas.joinToString("") { "        $it::class.java,\n" } + """
            |    )
            |
            |    val all: List<LogTemplate> get() = AREAS.flatMap { it.enumConstants.orEmpty().toList() }
            |
            |    val byWireId: Map<String, LogTemplate> by lazy { all.associateBy { it.wireId } }
            |}
            |""".trimMargin()

        /** The registry lines in name order, so the test does not fix the list's order. */
        fun sortRegistry(text: String): String {
            val lines = text.trimEnd('\n').split("\n")
            val reg = lines.filter { REGISTRY_LINE.matches(it) }
            val first = lines.indexOfFirst { REGISTRY_LINE.matches(it) }
            if (first < 0) return text
            return (lines.take(first) + reg.sorted() + lines.drop(first).filterNot { REGISTRY_LINE.matches(it) }).joinToString("\n")
        }

        private val REGISTRY_LINE = Regex("""^        [A-Z][A-Za-z]{1,40}Lines::class\.java,$""")
    }

    object Kinds {
        private val DECL = Regex("""\b(?:class|object|interface)\b""")
        private val SUPER = Regex("""^\s*:[^{\n]*\bLogTemplate\b""")
        private val PACKAGE_DECL = Regex("""^package com\.baba\.callvault\.utils\.safelog\.templates\s*$""", RegexOption.MULTILINE)
        private val ENUM_IMPL = Regex("""^enum class [A-Z][A-Za-z]{1,40}Lines\(override val text: String\) : LogTemplate \{$""")
        private const val TEMPLATES = "main/utils/safelog/templates/"

        fun problems(path: String, src: String): List<String> {
            val cl = GuardKit.clean(src)
            val m = cl.masked
            val out = mutableListOf<String>()
            val inTemplates = path.startsWith(TEMPLATES)
            if (!inTemplates && PACKAGE_DECL.containsMatchIn(cl.code)) out += "$path declares the templates package outside templates/"
            for (d in DECL.findAll(m)) {
                // The declaration's header: an optional name and type parameters, an optional primary constructor, then the supertypes.
                var i = d.range.last + 1
                while (i < m.length && m[i] != '(' && m[i] != ':' && m[i] != '{' && m[i] != '\n' && m[i] != '=') i++
                if (i < m.length && m[i] == '(') i = GuardKit.matching(m, i).let { if (it < 0) m.length else it + 1 }
                val rest = m.substring(minOf(i, m.length), minOf(m.length, i + MAX_HEADER))
                if (!SUPER.containsMatchIn(rest)) continue
                val line = cl.lineText(d.range.first)
                if (!inTemplates || !ENUM_IMPL.matches(line)) out += "$path:${cl.lineOf(d.range.first)} implements LogTemplate: $line"
            }
            return out
        }

        private const val MAX_HEADER = 400
    }

    companion object {
        const val HEADER_LINES = 7
        const val MAX_LINES = 800
        const val MAX_ENTRIES = 400
    }
}
