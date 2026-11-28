package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B2 F0b round 2 (BabApps #484, security review M1): the opt-in to the String forms of the always-on sinks is only as
 * strong as the places it can be written. [LegacyAlwaysOnOptInTest] counts the `@file:OptIn` headers, but a function-level
 * `@OptIn`, a `@Suppress("OPT_IN_USAGE_ERROR")`, a `typealias`, an import alias or a Gradle `-opt-in` would opt a file in
 * without raising that count. So the marker may be NAMED in `:app` main and debug sources only as:
 * - an `import` (no alias);
 * - the annotation `@LegacyAlwaysOnLine` itself (it marks a String form; it does not lift anything);
 * - a single-line `@file:OptIn(...)` header at the start of a line (the one shape optin-headers.sh writes, counted and listed
 *   by [LegacyAlwaysOnOptInTest]);
 * - the declaration `annotation class LegacyAlwaysOnLine` in its own file.
 * And no source may suppress an `OPT_IN_*` diagnostic, or name the marker in a string. In Gradle, `opt-in`/`optIn` with the
 * marker, or with this app's package, is allowed in exactly one block: the one that gives UNIT and ANDROID test sources the
 * opt-in (they still call the String forms).
 * Each rule has a sample that must trip it, and the allowed shapes have samples that must not.
 */
class LegacyOptInUseGuardTest {

    object Scanner {
        const val NAME = "LegacyAlwaysOnLine"
        const val MARKER_FILE = "main/utils/safelog/LegacyAlwaysOnLine.kt"

        private val IMPORT = Regex("""^import\s+[\w.]*\bLegacyAlwaysOnLine$""")
        private val FILE_HEADER = Regex("""^@file:OptIn\(\s*(?:[\w.]+::class\s*,\s*)*(?:[\w.]*\.)?LegacyAlwaysOnLine::class(?:\s*,\s*[\w.]+::class)*\s*\)$""")
        private val DECLARATION = Regex("""^annotation\s+class\s+LegacyAlwaysOnLine$""")
        private val SUPPRESS_OPT_IN = Regex("""Suppress\s*\([^)]*OPT_IN""")

        /** Problems with how a Kotlin source ([path] is `main/...` or `debug/...`) names the marker. */
        fun kotlinProblems(path: String, src: String): List<String> {
            val cl = GuardKit.clean(src)
            val out = mutableListOf<String>()
            if (SUPPRESS_OPT_IN.containsMatchIn(cl.code)) out += "a @Suppress of an OPT_IN diagnostic"
            val lines = cl.masked.lines()
            val offsets = lines.runningFold(0) { acc, l -> acc + l.length + 1 }
            // The marker named inside a string or char literal (visible in code, blanked in masked).
            if (Regex(NAME).findAll(cl.code).count() != Regex(NAME).findAll(cl.masked).count()) out += "the marker is named in a string literal"
            for (m in Regex(NAME).findAll(cl.masked)) {
                val lineNo = offsets.indexOfLast { it <= m.range.first }
                val line = lines[lineNo].trim()
                val ok = when {
                    path == MARKER_FILE && DECLARATION.matches(line) -> true
                    IMPORT.matches(line) -> true
                    FILE_HEADER.matches(lines[lineNo].trimEnd()) && lines[lineNo].startsWith("@file:OptIn") -> true
                    isAnnotationUse(cl.masked, m.range.first) -> true
                    else -> false
                }
                if (!ok) out += "line ${lineNo + 1}: `$line` names the marker in a form that is not counted"
            }
            return out
        }

        /** `@Name`, `@get:Name` or `@pkg.Name` (and not `::class` or an argument of another annotation). */
        private fun isAnnotationUse(masked: String, at: Int): Boolean {
            var i = at
            while (i > 0 && (masked[i - 1].isLetterOrDigit() || masked[i - 1] == '.' || masked[i - 1] == '_')) i--
            if (masked.startsWith("::class", at + NAME.length)) return false
            if (i > 0 && masked[i - 1] == '@') return true
            val before = masked.substring(maxOf(0, i - 12), i)
            return Regex("""@\w+:$""").containsMatchIn(before)
        }

        private val GRADLE_OPT_IN = Regex("""(?i)opt-?in""")
        private val SANCTIONED_BLOCK = Regex("""if\s*\(\s*name\.contains\("UnitTest"\)\s*\|\|\s*name\.contains\("AndroidTest"\)\s*\)\s*$""")

        /** Problems with how a build file ([path] is its file name) opts a source set in to the marker. */
        fun gradleProblems(path: String, src: String): List<String> {
            val cl = GuardKit.clean(src)
            val out = mutableListOf<String>()
            val lines = cl.code.lines()
            val offsets = lines.runningFold(0) { acc, l -> acc + l.length + 1 }
            for ((n, line) in lines.withIndex()) {
                val names = line.contains(NAME)
                val optIn = GRADLE_OPT_IN.containsMatchIn(line) && (line.contains("callvault") || line.contains("safelog"))
                if (!names && !optIn) continue
                if (names && !GRADLE_OPT_IN.containsMatchIn(line) && !path.endsWith("build.gradle.kts")) { out += "line ${n + 1}: names the marker in a build file"; continue }
                if (!path.endsWith("build.gradle.kts") || !inSanctionedBlock(cl.masked, cl.code, offsets[n])) out += "line ${n + 1}: `${line.trim()}` opts a source set in to the marker outside the test-source block"
            }
            return out
        }

        private fun inSanctionedBlock(masked: String, code: String, at: Int): Boolean {
            var depth = 0
            var i = at - 1
            while (i >= 0) {
                when (masked[i]) {
                    '}' -> depth++
                    '{' -> if (depth == 0) {
                        val head = code.substring(masked.lastIndexOf('\n', i).coerceAtLeast(0), i).trim()
                        return SANCTIONED_BLOCK.containsMatchIn(head)
                    } else depth--
                }
                i--
            }
            return false
        }
    }

    private fun kotlinSources(): List<Pair<String, String>> {
        val roots = listOf("main" to File(GuardKit.moduleDir, "src/main/java"), "debug" to File(GuardKit.moduleDir, "src/debug/java"))
        return roots.flatMap { (tag, root) ->
            root.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
                .map { "$tag/" + it.relativeTo(root).path.removePrefix("com/baba/callvault/") to it.readText() }.toList()
        }
    }

    private fun buildFiles(): List<Pair<String, String>> {
        val repo = GuardKit.moduleDir.canonicalFile.parentFile
        val candidates = listOf(File(repo, "build.gradle.kts"), File(repo, "settings.gradle.kts"), File(repo, "gradle.properties"),
            File(GuardKit.moduleDir.canonicalFile, "build.gradle.kts"), File(repo, "testapp-callsim/build.gradle.kts")) +
            File(repo, "gradle").listFiles { f -> f.isFile && (f.name.endsWith(".kts") || f.name.endsWith(".toml") || f.name.endsWith(".properties")) }.orEmpty().toList()
        return candidates.filter { it.isFile }.map { it.relativeTo(repo).path to it.readText() }
    }

    @Test
    fun theMarkerIsNamedOnlyWhereTheOptInRatchetsSeeIt() {
        val hits = kotlinSources().flatMap { (p, s) -> Scanner.kotlinProblems(p, s).map { "$p: $it" } }
        assertEquals("the opt-in can only be written as a counted file header (design §7.1); see this class's comment", emptyList<String>(), hits)
    }

    @Test
    fun noBuildFileOptsInToTheMarkerOutsideTheTestSourceBlock() {
        val files = buildFiles()
        assertTrue("the build files were not found", files.any { it.first.endsWith("app/build.gradle.kts") })
        val hits = files.flatMap { (p, s) -> Scanner.gradleProblems(p, s).map { "$p: $it" } }
        assertEquals(emptyList<String>(), hits)
        // The one sanctioned block exists, so the allowed shape is the real one.
        val app = files.first { it.first.endsWith("app/build.gradle.kts") }.second
        assertTrue("the test-source opt-in block is gone or changed", app.contains("""name.contains("UnitTest") || name.contains("AndroidTest")"""))
    }

    @Test
    fun everyWayToOptInQuietlyTrips() {
        fun trips(src: String, path: String = "main/x/Sample.kt") = Scanner.kotlinProblems(path, src).isNotEmpty()
        assertTrue("class-level @OptIn", trips("@OptIn(LegacyAlwaysOnLine::class)\nclass A { fun f() { CallEndLog.record(c, s) } }"))
        assertTrue("function-level @OptIn", trips("class A {\n    @OptIn(LegacyAlwaysOnLine::class)\n    fun f() { CallEndLog.record(c, s) }\n}"))
        assertTrue("qualified @OptIn", trips("@OptIn(x.y.LegacyAlwaysOnLine::class) fun f() {}"))
        assertTrue("@OptIn among others", trips("@OptIn(ExperimentalFoo::class, LegacyAlwaysOnLine::class)\nfun f() {}"))
        assertTrue("expression-level @OptIn", trips("fun f() {\n    @OptIn(LegacyAlwaysOnLine::class) val a = g()\n}"))
        assertTrue("suppressing the opt-in error", trips("@Suppress(\"OPT_IN_USAGE_ERROR\")\nfun f() {}"))
        assertTrue("file-level suppress", trips("@file:Suppress(\"UNUSED\", \"OPT_IN_USAGE\")\npackage x"))
        assertTrue("typealias", trips("typealias Quiet = LegacyAlwaysOnLine"))
        assertTrue("import alias", trips("import a.b.LegacyAlwaysOnLine as Quiet"))
        assertTrue("the marker in a string", trips("val n = \"LegacyAlwaysOnLine\""))
        assertTrue("a header split over lines", trips("@file:OptIn(\n    LegacyAlwaysOnLine::class,\n)\npackage x"))
        assertTrue("a header that is not at the start of a line", trips("package x\nclass A { @file:OptIn(LegacyAlwaysOnLine::class) val a = 1 }"))
        assertTrue("the declaration outside its own file", trips("annotation class LegacyAlwaysOnLine"))
        assertTrue("a debug source is scanned the same", trips("@OptIn(LegacyAlwaysOnLine::class) fun f() {}", "debug/x/Sample.kt"))
        assertTrue("the marker file may declare, not use", trips("annotation class LegacyAlwaysOnLine\n@OptIn(LegacyAlwaysOnLine::class) fun f() {}", Scanner.MARKER_FILE))
    }

    @Test
    fun theAllowedShapesDoNotTrip() {
        fun clean(src: String, path: String = "main/x/Sample.kt") = Scanner.kotlinProblems(path, src).isEmpty()
        assertTrue(clean("@file:OptIn(a.b.LegacyAlwaysOnLine::class)\n\npackage x"))
        assertTrue(clean("@file:OptIn(ExperimentalFoo::class, LegacyAlwaysOnLine::class)\npackage x"))
        assertTrue(clean("import a.b.LegacyAlwaysOnLine\nclass A {\n    @LegacyAlwaysOnLine\n    fun f(line: String) {}\n}"))
        assertTrue(clean("class A @LegacyAlwaysOnLine constructor(private val log: (String) -> Unit)"))
        assertTrue(clean("class A {\n    @LegacyAlwaysOnLine private fun f(line: String) {}\n}"))
        assertTrue(clean("// @OptIn(LegacyAlwaysOnLine::class) is what a batch deletes\nfun f() {}"))
        assertTrue(clean("@RequiresOptIn(\"x\")\n@Retention(AnnotationRetention.RUNTIME)\nannotation class LegacyAlwaysOnLine", Scanner.MARKER_FILE))
        assertTrue(clean("@OptIn(ExperimentalMaterial3Api::class)\nfun f() {}"))
    }

    @Test
    fun everyGradleOptInTrips() {
        fun trips(src: String, path: String = "app/build.gradle.kts") = Scanner.gradleProblems(path, src).isNotEmpty()
        assertTrue("optIn in a kotlin block", trips("kotlin {\n    compilerOptions.optIn.add(\"a.b.LegacyAlwaysOnLine\")\n}"))
        assertTrue("a -opt-in flag", trips("kotlinOptions.freeCompilerArgs += listOf(\"-opt-in=a.b.LegacyAlwaysOnLine\")"))
        assertTrue("a -Xopt-in flag", trips("freeCompilerArgs.add(\"-Xopt-in=a.b.LegacyAlwaysOnLine\")"))
        assertTrue("the package, split off the name", trips("freeCompilerArgs.add(\"-opt-in=\" + \"com.baba.callvault.\" + \"utils\")"))
        assertTrue("every Kotlin compile task", trips("tasks.withType<KotlinCompile>().configureEach {\n    compilerOptions.optIn.add(\"a.LegacyAlwaysOnLine\")\n}"))
        assertTrue("the wrong block (release)", trips("tasks.withType<KotlinCompile>().configureEach {\n    if (name.contains(\"Release\")) {\n        compilerOptions.optIn.add(\"a.LegacyAlwaysOnLine\")\n    }\n}"))
        assertTrue("a main block beside the test one", trips("if (name.contains(\"UnitTest\") || name.contains(\"Main\")) {\n    compilerOptions.optIn.add(\"a.LegacyAlwaysOnLine\")\n}"))
        assertTrue("a properties file", trips("kotlin.optIn=a.LegacyAlwaysOnLine", "gradle.properties"))
        assertTrue("a version catalog", trips("optin = \"a.LegacyAlwaysOnLine\"", "gradle/libs.versions.toml"))
    }

    @Test
    fun theTestSourceBlockAndOtherOptInsDoNotTrip() {
        fun clean(src: String) = Scanner.gradleProblems("app/build.gradle.kts", src).isEmpty()
        assertTrue(clean("tasks.withType<KotlinCompile>().configureEach {\n    if (name.contains(\"UnitTest\") || name.contains(\"AndroidTest\")) {\n        compilerOptions.optIn.add(\"a.b.LegacyAlwaysOnLine\")\n    }\n}"))
        assertTrue(clean("// optIn LegacyAlwaysOnLine is for tests only\nval x = 1"))
        assertTrue(clean("kotlin { compilerOptions.optIn.add(\"kotlin.RequiresOptIn\") }"))
    }
}
