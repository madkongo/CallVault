package com.baba.callvault.utils.safelog

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * G12-B2 F0a (BabApps #484, design W3-G12B2 §6.1 items 2, 4 and 7, §6.2's NumberLaunderGuard, §5.3's SafeWireSites):
 * the guards that keep the wall closed. Every rule has a sample that must trip it.
 */
class SafeLogWallGuardsTest {

    // ---- item 2: SafeLogApiInventoryTest ----

    /**
     * An ALLOW-list (security M1, F0a r2): every bytecode-public method and constructor of the safe-log API (public and
     * `internal`, which is public in bytecode) whose parameter types are not ALL on [Inventory.SAFE] is listed in
     * `guard-sites/SafeLogApi.tsv` with its golden test class. So any new text-carrying shape (a String, `vararg String`,
     * CharArray, Sequence, Any, a generic, a Reader …) fails until it is reviewed. A stale row fails, and every golden must
     * exist and hold a leak sample.
     */
    @Test
    fun everyApiMethodTakingAnUnlistedTypeIsListedWithItsGolden() {
        val found = Inventory.signatures(Inventory.apiClasses())
        val listed = Inventory.rows()
        assertEquals("SafeLogApi.tsv is out of date (a new door, or a stale row)", found.sorted(), listed.keys.sorted())
        for ((sig, golden) in listed) {
            val file = File(GuardKit.testRoot, "utils/safelog/$golden.kt")
            assertTrue("$sig: golden $golden does not exist", file.isFile)
            assertTrue("$sig: golden $golden holds no leak sample", LEAK_SAMPLES.any { file.readText().contains(it) })
        }
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    class VarargDoor { fun raw(vararg p: String) = 0 }

    @Suppress("unused", "UNUSED_PARAMETER")
    class AnyDoor { fun raw(p: Any) = 0 }

    @Suppress("unused", "UNUSED_PARAMETER")
    class SequenceDoor { fun raw(p: Sequence<String>) = 0 }

    @Suppress("unused", "UNUSED_PARAMETER")
    class OtherDoors {
        fun chars(p: CharArray) = 0
        fun <T> generic(p: T) = 0
        fun reader(p: java.io.Reader) = 0
        fun builder(p: StringBuilder) = 0
        fun ints(p: Set<String>) = 0
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    class SafeShapes {
        fun ok(a: Int, b: Long, c: Arg, d: ListSep, e: Throwable, f: Set<Int>, g: List<Arg>, vararg h: Arg) = 0
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    class CtorDoor(p: String)

    /** The mutation samples: each unsafe shape is found, and a method of only safe types is not. */
    @Test
    fun inventoryFindsEveryUnlistedShape() {
        for (door in listOf(VarargDoor::class.java, AnyDoor::class.java, SequenceDoor::class.java, CtorDoor::class.java)) {
            assertEquals(door.simpleName, 1, Inventory.signatures(listOf(door.simpleName to door)).size)
        }
        assertEquals(5, Inventory.signatures(listOf("OtherDoors" to OtherDoors::class.java)).size)
        assertEquals(emptyList<String>(), Inventory.signatures(listOf("SafeShapes" to SafeShapes::class.java)))
        assertTrue(Inventory.signatures(Inventory.apiClasses()).any { it.startsWith("Arg.Companion.recording(") })
    }

    /** CallerName is never a factory's parameter: a value class compiles to a mangled name (`name-hash`). */
    @Test
    fun noFactoryTakesACallerName() {
        val mangled = Inventory.apiClasses().flatMap { (_, c) -> c.declaredMethods.toList() }.filter { it.name.contains('-') }
        assertEquals(emptyList<String>(), mangled.map { it.toString() })
    }

    object Inventory {
        fun apiClasses(): List<Pair<String, Class<*>>> = listOf(
            "Arg" to Arg::class.java,
            "Arg.Companion" to Arg.Companion::class.java,
            "SafeLine" to SafeLine::class.java,
            "SafeLine.Companion" to SafeLine.Companion::class.java,
            "Vocabulary" to Vocabulary::class.java,
            "Vocabulary.Companion" to Vocabulary.Companion::class.java,
            "SafeWire" to SafeWire::class.java,
            "LogSalt" to LogSalt::class.java,
            "FailureText" to FailureText::class.java,
            "FailureText.Facts" to FailureText.Facts::class.java,
            "RecordingName" to RecordingName::class.java,
            "HostClass" to HostClass::class.java,
        )

        private const val P = "com.baba.callvault.utils.safelog."

        /** The parameter types that carry no free text, as their generic type names. */
        val SAFE: Set<String> = setOf(
            "int", "long", "double", "boolean",
            "${P}Arg", "${P}Arg[]", "${P}SafeLine", "${P}templates.LogTemplate", "${P}ArgKind", "${P}ListSep", "${P}Vocabulary",
            "${P}WireBudget", "${P}FailureText${'$'}Facts", "java.lang.Enum<?>", "java.lang.Throwable", "java.lang.Thread",
            "kotlin.reflect.KClass<?>", "java.util.Set<java.lang.Integer>", "java.util.List<${P}Arg>", "java.util.List<? extends ${P}Arg>",
        )

        /** Bytecode-public, non-synthetic members: an internal method's `${'$'}module` suffix is dropped from its name. */
        fun signatures(classes: List<Pair<String, Class<*>>>): List<String> = classes.flatMap { (owner, cls) ->
            val methods = cls.declaredMethods.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }
                .filter { m -> m.genericParameterTypes.any { it.typeName !in SAFE } }
                .map { m -> "$owner.${m.name.substringBefore('$')}(${m.parameterTypes.joinToString(",") { it.typeName }})" }
            val ctors = cls.declaredConstructors.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }
                .filter { c -> c.genericParameterTypes.any { it.typeName !in SAFE } }
                .map { c -> "$owner.<init>(${c.parameterTypes.joinToString(",") { it.typeName }})" }
            methods + ctors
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
        // F0a r2: the test-only resets, the salt read and the first-wins installs.
        for (s in listOf("Vocabulary.resetForTest()", "LogSalt.resetForTest()", "val s = LogSalt.current()", "LogSalt.install(salt)",
            "Vocabulary.install(v)",
            // F0b (F0a r1 carry): the same calls through the companion's or the object's explicit name.
            "Vocabulary.Companion.install(v)", "Vocabulary . Companion . install(v)", "Vocabulary.Companion.resetForTest()",
            "val s = LogSalt.INSTANCE.current()", "LogSalt.INSTANCE.install(salt)", "LogSalt.INSTANCE.resetForTest()",
            "val l = SafeWire.INSTANCE.decode(text, true)")) assertTrue("missed: $s", Bypass.problems("main/x/Sample.kt", s).isNotEmpty())
        assertTrue(Bypass.problems("main/utils/safelog/Other.kt", "Vocabulary.resetForTest()").isNotEmpty())
        assertEquals(emptyList<String>(), Bypass.problems("main/utils/safelog/SafeLog.kt", "internal fun resetForTest() = ref.set(null)"))
        assertTrue(Bypass.problems("main/utils/safelog/Other.kt", "fun f() { resetForTest() }").isNotEmpty())
        assertEquals(emptyList<String>(), Bypass.problems("main/services/X.kt", "internal fun resetForTest() {}\nfun g() = resetForTest()"))
        assertEquals(emptyList<String>(), Bypass.problems("test/x/OtherTest.kt", "LogSalt.resetForTest(); Vocabulary.install(v)"))
        // F0b: the one sanctioned install site (guard-sites/SafeLogInstallSites.tsv) may install; the same call anywhere else in main is flagged.
        assertEquals(emptyList<String>(), Bypass.problems("main/system/diagnostics/SafeLogStart.kt", "LogSalt.install(s)\nVocabulary.install(v)"))
        assertTrue(Bypass.problems("main/server/RecorderServer.kt", "Vocabulary.install(v)").isNotEmpty())
        assertTrue(Bypass.problems("main/CallVaultApplication.kt", "LogSalt.install(s)").isNotEmpty())
        assertTrue(Bypass.problems("main/x/Sample.java", "class A { Object o = com.baba.callvault.utils.safelog.SafeLine.class; }").isNotEmpty())
        // The package itself: SafeWire.kt holds the marker, and its own tests hold every sample.
        assertEquals(emptyList<String>(), Bypass.problems("main/utils/safelog/SafeWire.kt", "private const val MARKER = $q\\u0001SL2\\u001F$q"))
        assertEquals(emptyList<String>(), Bypass.problems("test/utils/safelog/X.kt", samples.joinToString("\n")))
        assertEquals(emptyList<String>(), Bypass.problems("main/x/Ok.kt", "import com.baba.callvault.utils.safelog.Arg\nval a = Arg.count(1)"))
    }

    object Bypass {
        /** Source-scanning guards whose SAMPLES name `SafeLine` in a string (the scanner's own rules). They are still refused a literal of the package name. */
        private val LITERAL_EXEMPT = setOf("test/guards/AlwaysOnLogScanGuardTest.kt", "test/guards/LegacyAlwaysOnOptInTest.kt", "test/guards/LongNumberSinkGuardTest.kt", "test/guards/SkeletonSitesGuardTest.kt")
        private val SUPPRESS = Regex("""@(?:file:)?Suppress\s*\([^)]*INVISIBLE_(?:MEMBER|REFERENCE)""")
        private val PACKAGE_ONLY = Regex("""utils\.safelog""")
        private val PACKAGE_LITERAL = Regex("""utils\.safelog|SafeLine""")
        private val FOR_NAME = Regex("""forName\s*\(""")
        private val API_NAME = Regex("""\b(?:SafeLine|Arg|ArgKind|Vocabulary|LogSalt|SafeWire|LogTemplate|TemplateRegistry|[A-Z][A-Za-z]{1,40}Lines)\b""")
        private const val API_PACKAGE = "com.baba.callvault.utils.safelog"
        private val IMPORT = Regex("""^import com\.baba\.callvault\.utils\.safelog\b""", RegexOption.MULTILINE)
        private val REFLECTION = Regex("""\bgetDeclaredConstructors?\b|\bdeclaredConstructors\b|\.constructors\b|\bprimaryConstructor\b|\bisAccessible\s*=\s*true|\bsetAccessible\s*\(|\btrySetAccessible\s*\(""")
        private val UNSAFE = Regex("""\bsun\.misc\.Unsafe\b|\bjdk\.internal\.misc\.Unsafe\b|\ballocateInstance\b""")
        private val MARKER = Regex("""\\u0001SL2|\u0001SL2""")
        // Only the safe-log resets: other classes (AppCallMissWatch) have their own resetForTest.
        private val RESET_CALL = Regex("""\b(?:Vocabulary|LogSalt)(?:\s*\.\s*(?:Companion|INSTANCE))?\s*\.\s*resetForTest\s*\(""")
        private val OWN_RESET_CALL = Regex("""(?<!fun )\bresetForTest\s*\(""")
        private val SALT_READ = Regex("""\bLogSalt(?:\s*\.\s*(?:Companion|INSTANCE))?\s*\.\s*current\b""")
        private val INSTALL = Regex("""\b(?:LogSalt|Vocabulary)(?:\s*\.\s*(?:Companion|INSTANCE))?\s*\.\s*install\s*\(""")
        private val DECODE = Regex("""\bSafeWire(?:\s*\.\s*(?:Companion|INSTANCE))?\s*\.\s*decode\s*\(""")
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
                if ((if (path in LITERAL_EXEMPT) PACKAGE_ONLY else PACKAGE_LITERAL).containsMatchIn(lit.second)) out += "line ${lit.first}: a string literal names the safe-log package or SafeLine"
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
            // F0a r2 (security L5, general L9): test-only resets, the salt read and the first-wins installs stay closed.
            if (path.startsWith("main/") && (RESET_CALL.containsMatchIn(cl.masked) || ownMain && OWN_RESET_CALL.containsMatchIn(cl.masked))) {
                out += "resetForTest called from main code"
            }
            if (!ownMain && SALT_READ.containsMatchIn(cl.masked)) out += "LogSalt.current read outside utils/safelog"
            if (path.startsWith("main/") && !ownMain && INSTALL.containsMatchIn(cl.masked) && path !in INSTALL_SITES) {
                out += "LogSalt/Vocabulary.install outside guard-sites/SafeLogInstallSites.tsv"
            }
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

        private val INSTALL_SITES: Set<String> by lazy {
            File(GuardKit.moduleDir, "src/test/resources/guard-sites/SafeLogInstallSites.tsv").readLines()
                .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringBefore('\t') }.toSet()
        }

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
