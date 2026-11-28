package com.baba.callvault.utils.safelog

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * G12-B2 F0a (BabApps #484, design W3-G12B2 §6.1 items 2, 4 and 7, §6.2's NumberLaunderGuard, §5.3's SafeWireSites):
 * the guards that keep the wall closed. Every rule has a sample that must trip it.
 */
class SafeLogWallGuardsTest {

    // ---- item 2: SafeLogApiInventoryTest ----

    /**
     * Every public method of the API objects that takes a String, a CharSequence, a function, a ByteArray or a
     * collection is listed in `guard-sites/SafeLogApi.tsv` with its golden test class; a new method fails, a stale row
     * fails, and every named golden class must exist and hold a leak sample.
     */
    @Test
    fun everyTextTakingApiMethodIsListedWithItsGolden() {
        val found = Inventory.signatures()
        val listed = Inventory.rows()
        assertEquals("SafeLogApi.tsv is out of date (a new door, or a stale row)", found.sorted(), listed.keys.sorted())
        for ((sig, golden) in listed) {
            val file = File(GuardKit.testRoot, "utils/safelog/$golden.kt")
            assertTrue("$sig: golden $golden does not exist", file.isFile)
            assertTrue("$sig: golden $golden holds no leak sample", LEAK_SAMPLES.any { file.readText().contains(it) })
        }
    }

    @Test
    fun inventoryFindsATextTakingMethod() {
        assertTrue(Inventory.takesText(String::class.java.getMethod("concat", String::class.java)))
        assertTrue(!Inventory.takesText(Integer::class.java.getMethod("compareTo", Integer::class.java)))
        assertTrue(Inventory.signatures().any { it.startsWith("Arg.Companion.recording(") })
    }

    /** CallerName is never a factory's parameter: a value class compiles to a mangled name (`name-hash`). */
    @Test
    fun noFactoryTakesACallerName() {
        val mangled = Inventory.apiClasses().flatMap { (_, c) -> c.declaredMethods.toList() }.filter { it.name.contains('-') }
        assertEquals(emptyList<String>(), mangled.map { it.toString() })
    }

    object Inventory {
        fun apiClasses(): List<Pair<String, Class<*>>> = listOf(
            "Arg.Companion" to Arg.Companion::class.java,
            "SafeLine.Companion" to SafeLine.Companion::class.java,
            "Vocabulary.Companion" to Vocabulary.Companion::class.java,
            "SafeWire" to SafeWire::class.java,
            "LogSalt" to LogSalt::class.java,
        )

        private val TEXT_TYPES = listOf(
            CharSequence::class.java, Function::class.java, ByteArray::class.java, Collection::class.java, Map::class.java,
            Iterable::class.java,
        )

        fun takesText(m: Method): Boolean = m.parameterTypes.any { p ->
            p == String::class.java || TEXT_TYPES.any { it.isAssignableFrom(p) } || p.name.startsWith("kotlin.jvm.functions.") ||
                p.name.startsWith("kotlin.Function")
        }

        /** `Owner.method(param, types)`; an internal method's `$module` suffix is dropped, so the row does not depend on the variant. */
        fun signatures(): List<String> = apiClasses().flatMap { (owner, cls) ->
            cls.declaredMethods.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && takesText(it) }
                .map { m -> "$owner.${m.name.substringBefore('$')}(${m.parameterTypes.joinToString(",") { it.typeName }})" }
        }.distinct()

        fun rows(): Map<String, String> = File(GuardKit.moduleDir, "src/test/resources/guard-sites/SafeLogApi.tsv").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.split('\t').let { it[0] to it[1] } }
    }

    // ---- item 4: no way round the wall ----

    @Test
    fun nothingReachesRoundTheWall() {
        val hits = Bypass.sources().flatMap { (path, text) -> Bypass.problems(path, text).map { "$path: $it" } }
        assertEquals(emptyList<String>(), hits)
    }

    @Test
    fun bypassMutationSamplesTrip() {
        val q = '"'
        val samples = listOf(
            "@Suppress(${q}INVISIBLE_MEMBER$q, ${q}INVISIBLE_REFERENCE$q)\nfun f() {}",
            "@file:Suppress(${q}INVISIBLE_REFERENCE$q)",
            "freeCompilerArgs += ${q}-Xfriend-paths=/x$q",
            "val c = Class.forName(${q}com.baba.callvault.utils.safelog.Arg$q)",
            "val n = ${q}utils.safelog$q + ${q}.Arg$q",
            "val n = ${q}Safe$q + ${q}Line$q; val m = ${q}SafeLine$q",
            "val c = Class.forName(pkg + ${q}Arg$q)",
            "import com.baba.callvault.utils.safelog.Arg\nval k = Arg::class.java.getDeclaredConstructor()",
            "import com.baba.callvault.utils.safelog.SafeLine\nval k = SafeLine::class.java.declaredConstructors",
            "import com.baba.callvault.utils.safelog.Arg\nval k = Arg::class.constructors",
            "import com.baba.callvault.utils.safelog.Arg\nval k = Arg::class.primaryConstructor",
            "import com.baba.callvault.utils.safelog.Vocabulary\nfun f(c: java.lang.reflect.Constructor<*>) { c.isAccessible = true }",
            "import com.baba.callvault.utils.safelog.Arg\nfun f(c: java.lang.reflect.Constructor<*>) { c.setAccessible(true) }",
            "import com.baba.callvault.utils.safelog.Arg\nfun f(c: java.lang.reflect.Constructor<*>) { c.trySetAccessible() }",
            "val u = sun.misc.Unsafe::class.java",
            "val u = jdk.internal.misc.Unsafe::class.java",
            "fun f(u: Any) = u.allocateInstance(X::class.java)",
            "val wire = $q\\u0001SL2\\u001F$q",
            "val wire = ${q}\u0001SL2$q",
            "val line = SafeWire.decode(text, true)",
        )
        for (s in samples) assertTrue("missed: $s", Bypass.problems("main/x/Sample.kt", s).isNotEmpty())
        assertTrue(Bypass.problems("main/x/Sample.java", "class A { Object o = com.baba.callvault.utils.safelog.SafeLine.class; }").isNotEmpty())
        // The package itself: SafeWire.kt holds the marker, and its own tests hold every sample.
        assertEquals(emptyList<String>(), Bypass.problems("main/utils/safelog/SafeWire.kt", "private const val MARKER = $q\\u0001SL2\\u001F$q"))
        assertEquals(emptyList<String>(), Bypass.problems("test/utils/safelog/X.kt", samples.joinToString("\n")))
        assertEquals(emptyList<String>(), Bypass.problems("main/x/Ok.kt", "import com.baba.callvault.utils.safelog.Arg\nval a = Arg.count(1)"))
    }

    object Bypass {
        private val SUPPRESS = Regex("""@(?:file:)?Suppress\s*\([^)]*INVISIBLE_(?:MEMBER|REFERENCE)""")
        private val PACKAGE_LITERAL = Regex("""utils\.safelog|SafeLine""")
        private val FOR_NAME = Regex("""forName\s*\(""")
        private val API_NAME = Regex("""\b(?:SafeLine|Arg|ArgKind|Vocabulary|LogSalt|SafeWire|LogTemplate|TemplateRegistry|[A-Z][A-Za-z]{1,40}Lines)\b""")
        private const val API_PACKAGE = "com.baba.callvault.utils.safelog"
        private val IMPORT = Regex("""^import com\.baba\.callvault\.utils\.safelog\b""", RegexOption.MULTILINE)
        private val REFLECTION = Regex("""\bgetDeclaredConstructors?\b|\bdeclaredConstructors\b|\.constructors\b|\bprimaryConstructor\b|\bisAccessible\s*=\s*true|\bsetAccessible\s*\(|\btrySetAccessible\s*\(""")
        private val UNSAFE = Regex("""\bsun\.misc\.Unsafe\b|\bjdk\.internal\.misc\.Unsafe\b|\ballocateInstance\b""")
        private val MARKER = Regex("""\\u0001SL2|\u0001SL2""")
        private val DECODE = Regex("""\bSafeWire\s*\.\s*decode\s*\(""")
        private val JAVA_NAMES = Regex("""safelog|SafeLine|SafeWire|LogTemplate""")

        /** :app main and test, testapp-callsim, and the build files. */
        fun sources(): List<Pair<String, String>> {
            val repo = GuardKit.moduleDir.canonicalFile.parentFile
            val roots = listOf("main" to File(GuardKit.moduleDir, "src/main/java"), "test" to File(GuardKit.moduleDir, "src/test/java"),
                "testapp" to File(repo, "testapp-callsim/src"))
            val code = roots.flatMap { (tag, root) ->
                root.walkTopDown().filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
                    .map { "$tag/" + it.relativeTo(root).path.removePrefix("com/baba/callvault/") to it.readText() }.toList()
            }
            val build = listOf(File(repo, "build.gradle.kts"), File(GuardKit.moduleDir, "build.gradle.kts"), File(repo, "gradle.properties"),
                File(repo, "testapp-callsim/build.gradle.kts")).filter { it.isFile }.map { "build/${it.name}" to it.readText() }
            return (code + build).sortedBy { it.first }
        }

        fun problems(path: String, text: String): List<String> {
            if (path.startsWith("test/utils/safelog/")) return emptyList()
            val ownMain = path.startsWith("main/utils/safelog/")
            val out = mutableListOf<String>()
            if (path.startsWith("build/")) {
                if (text.contains("-Xfriend-paths")) out += "-Xfriend-paths"
                return out
            }
            if (path.endsWith(".java")) {
                if (JAVA_NAMES.containsMatchIn(text)) out += "a .java file names the safe-log API"
                return out
            }
            val cl = GuardKit.clean(text)
            if (SUPPRESS.containsMatchIn(cl.code)) out += "@Suppress of INVISIBLE_MEMBER / INVISIBLE_REFERENCE"
            if (cl.code.contains("-Xfriend-paths")) out += "-Xfriend-paths"
            for (lit in literals(cl)) {
                if (PACKAGE_LITERAL.containsMatchIn(lit.second)) out += "line ${lit.first}: a string literal names the safe-log package or SafeLine"
            }
            for ((n, line) in cl.code.lines().withIndex()) {
                if (FOR_NAME.containsMatchIn(line) && literalsOf(line).any { it.contains("Arg") || it.contains("safelog") }) out += "line ${n + 1}: forName next to an API name"
            }
            val namesApi = ownMain || IMPORT.containsMatchIn(cl.code) || (cl.masked.contains(API_PACKAGE) && API_NAME.containsMatchIn(cl.masked))
            if (namesApi && REFLECTION.containsMatchIn(cl.masked)) {
                out += "reflection in a file that uses the safe-log API"
            }
            if (UNSAFE.containsMatchIn(cl.masked)) out += "Unsafe / allocateInstance"
            if (!(ownMain && path.endsWith("/SafeWire.kt")) && MARKER.containsMatchIn(cl.code)) out += "the SafeWire marker outside SafeWire.kt"
            if (!ownMain && DECODE.containsMatchIn(cl.masked) && path !in SAFE_WIRE_SITES) out += "SafeWire.decode outside guard-sites/SafeWireSites.tsv"
            return out
        }

        /** (line, content) of each string literal: the code text where the masked text was blanked. */
        private fun literals(cl: Cleaned): List<Pair<Int, String>> {
            val out = mutableListOf<Pair<Int, String>>()
            var i = 0
            while (i < cl.code.length) {
                if (cl.code[i] != cl.masked[i]) {
                    val start = i
                    while (i < cl.code.length && cl.code[i] != cl.masked[i]) i++
                    out += cl.lineOf(start) to cl.code.substring(start, i)
                } else {
                    i++
                }
            }
            return out
        }

        private fun literalsOf(line: String): List<String> = Regex(""""((?:[^"\\]|\\.)*)"""").findAll(line).map { it.groupValues[1] }.toList()

        private val SAFE_WIRE_SITES: Set<String> by lazy {
            File(GuardKit.moduleDir, "src/test/resources/guard-sites/SafeWireSites.tsv").readLines()
                .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringBefore('\t') }.toSet()
        }
    }

    // ---- item 7: ApiPurityTest ----

    @Test
    fun theSafeLogPackageUsesNoAndroidApi() {
        val dir = File(GuardKit.mainRoot, "utils/safelog")
        val files = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()
        assertTrue(files.size >= 20)
        assertEquals(emptyList<String>(), files.filter { Purity.usesAndroid(it.readText()) }.map { it.name })
    }

    @Test
    fun purityMutationSamplesTrip() {
        assertTrue(Purity.usesAndroid("import android.content.Context"))
        assertTrue(Purity.usesAndroid("val t = android.os.SystemClock.elapsedRealtime()"))
        assertTrue(!Purity.usesAndroid("import androidx.annotation.VisibleForTesting\nval s = \"com.android.shell\""))
    }

    object Purity {
        private val ANDROID = Regex("""(?<![\w.])android\.[a-z]""")
        fun usesAndroid(text: String): Boolean = ANDROID.containsMatchIn(GuardKit.clean(text).masked)
    }

    // ---- §6.2: NumberLaunderGuardTest ----

    /** `toLong()`, `toInt()` or `toDouble()` of a digits-only filter of a string, in :app main, unless listed with a reason. */
    @Test
    fun noDigitsOnlyFilterIsTurnedIntoANumber() {
        val listed = File(GuardKit.moduleDir, "src/test/resources/guard-sites/NumberLaunder.tsv").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringBefore('\t') }.toSet()
        val hits = GuardKit.mainSources().flatMap { (p, s) -> Launder.hits(s).map { "$p:$it" } }.filter { it !in listed }
        assertEquals(emptyList<String>(), hits)
    }

    @Test
    fun launderMutationSamplesTrip() {
        val samples = listOf(
            "val n = number.filter { it.isDigit() }.toLong()",
            "val n = number.filter(Char::isDigit).toInt()",
            "val n = number.replace(Regex(\"[^0-9]\"), \"\").toLongOrNull()",
            "val n = number.replace(Regex(\"\\\\D\"), \"\").toDouble()",
            "val digits = number.filter { it.isDigit() }\nval n = digits.toLong()",
        )
        for (s in samples) assertEquals("missed: $s", 1, Launder.hits(s).size)
        assertEquals(0, Launder.hits("val digits = raw.filter { it.isDigit() }\nreturn digits.takeLast(9)").size)
    }

    object Launder {
        private val FILTER = Regex("""filter\s*\{\s*it\.isDigit\(\)\s*\}|filter\s*\(\s*Char::isDigit\s*\)|replace\s*\(\s*Regex\s*\(\s*"(?:\[\^0-9\]|\\\\D)"\s*\)\s*,\s*""\s*\)""")
        private val TO_NUMBER = Regex("""^\s*\.\s*to(?:Long|Int|Double)(?:OrNull)?\s*\(""")
        private val ASSIGNED = Regex("""\b(?:val|var)\s+(\w+)\s*=[^\n]*$""")

        /** Line numbers of each launder: the filter's result converted at once, or a val holding it converted later in the file. */
        fun hits(src: String): List<Int> {
            val cl = GuardKit.clean(src)
            val out = mutableListOf<Int>()
            for (m in FILTER.findAll(cl.code)) {
                val after = cl.code.substring(m.range.last + 1)
                if (TO_NUMBER.containsMatchIn(after)) { out += cl.lineOf(m.range.first); continue }
                val lineStart = cl.code.lastIndexOf('\n', m.range.first) + 1
                val name = ASSIGNED.find(cl.code.substring(lineStart, m.range.first))?.groupValues?.get(1) ?: continue
                if (Regex("""\b${Regex.escape(name)}\s*\.\s*to(?:Long|Int|Double)(?:OrNull)?\s*\(""").containsMatchIn(after)) out += cl.lineOf(m.range.first)
            }
            return out
        }
    }

    companion object {
        /** A golden must hold at least one of the leak samples of design §10. */
        val LEAK_SAMPLES = listOf("Dana", "Cohen", "Levi", "192.168", "501234567", "x-dana", "com.bank.app")
    }
}

private typealias Cleaned = com.baba.callvault.guards.Cleaned
