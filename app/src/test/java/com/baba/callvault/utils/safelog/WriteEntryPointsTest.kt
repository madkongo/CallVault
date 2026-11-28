/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * G12-B2 F0b (BabApps #484, design W3-G12B2 §6.1 item 3, §3, general review M1): the named write entry points of the
 * always-on files. The methods are read from the COMPILED classes; the marker (BINARY retention, for lint) is read from the source:
 * - every non-private method of an entry point that takes a String or CharSequence carries [LegacyAlwaysOnLine];
 * - every entry point that has a String form also has a form that takes a [SafeLine] (a listed exception names the group
 *   that adds it, and why it is not here yet);
 * - the state queue's `postState` takes no text at all (it carries durable state, not log text);
 * - the one internal re-queue of already-rendered text is called from the two files that own it.
 * After F-end none of them has a String form (the exceptions list then empties with the marker).
 */
class WriteEntryPointsTest {

    /** Class name to the names of its write entry points. */
    private val entryPoints: Map<String, Set<String>> = mapOf(
        "com.baba.callvault.system.diagnostics.CallEndLog" to setOf("record", "decision", "timedProbe"),
        "com.baba.callvault.system.diagnostics.CallDecisionJournal" to setOf("record"),
        "com.baba.callvault.system.diagnostics.AlwaysOnWriter" to setOf("post", "submit", "postState"),
        "com.baba.callvault.system.diagnostics.AlwaysOnFile" to setOf("record"),
        "com.baba.callvault.integrations.adb.UsbDebuggingEvents" to setOf("record"),
        "com.baba.callvault.integrations.adb.TransportTimeline" to setOf("event", "snapshot", "recorderDied"),
        "com.baba.callvault.system.storage.DriveCopyJournal" to setOf("record"),
        "com.baba.callvault.integrations.adb.SwitchLog" to setOf("line"),
        "com.baba.callvault.utils.SetupJournal" to setOf("record"),
    )

    /** Entry points whose SafeLine form is another job's (reason). Their String forms are marked all the same. */
    private val noSafeLineFormYet = mapOf(
        "com.baba.callvault.integrations.adb.TransportTimeline.snapshot" to "F0c: needs TransportTimeline.render as a SafeLine (design §1.3)",
        "com.baba.callvault.integrations.adb.TransportTimeline.recorderDied" to "F0c: needs deathLine and AdbShell's property readers as SafeLines (design §1.3)",
        "com.baba.callvault.utils.SetupJournal.record" to "F0c: SetupLog and SetupTag (design §4.2); until then the journal is fed by AppLogger",
        "com.baba.callvault.system.diagnostics.AlwaysOnWriter.postState" to "carries durable state, not log text (design §3)",
    )

    private fun methods(cls: String, names: Set<String>): List<Method> =
        Class.forName(cls).declaredMethods.filter { it.name in names && !it.isSynthetic && !Modifier.isPrivate(it.modifiers) }

    /** A raw text form: a String or CharSequence parameter and no typed (Arg or SafeLine) one beside it (timedProbe's name is checked inside). */
    private fun takesText(m: Method) = m.parameterTypes.any { it == String::class.java || it == CharSequence::class.java } && !takesSafeLine(m)

    private fun takesSafeLine(m: Method) = m.parameterTypes.any { it == SafeLine::class.java || it == Arg::class.java }

    /** A declaration the marker sits on, read from the source: its name, its parameter text, and whether it is private. */
    data class MarkedFun(val name: String, val params: String, val isPrivate: Boolean)

    private val MARKER = Regex("""@LegacyAlwaysOnLine\b(?!\s*::)""")
    private val FUN = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?(\w+)\s*\(""")

    /** The functions of [cls]'s source file that carry the marker (the marker has BINARY retention, so source is where it is read). */
    fun markedFuns(source: String): List<MarkedFun> {
        val cl = GuardKit.clean(source)
        return MARKER.findAll(cl.masked).mapNotNull { m ->
            val fn = FUN.find(cl.masked, m.range.last + 1)?.takeIf { it.range.first - m.range.last < 300 } ?: return@mapNotNull null
            val between = cl.masked.substring(m.range.last + 1, fn.range.first)
            if (between.contains("class ") || between.contains(";")) return@mapNotNull null
            val open = fn.range.last
            val close = GuardKit.matching(cl.masked, open)
            MarkedFun(fn.groupValues[1], cl.code.substring(open + 1, close), Regex("""\bprivate\b""").containsMatchIn(between))
        }.toList()
    }

    private fun marked(cls: String): List<MarkedFun> = markedFuns(File(GuardKit.mainRoot, fileOf(cls)).readText())

    private val TEXT_PARAM = Regex("""\b(?:String|CharSequence)\b""")
    private val TYPED_PARAM = Regex("""\b(?:SafeLine|Arg)\b""")

    private fun isMarkedText(cls: String, m: Method) = marked(cls).any { it.name == m.name && !it.isPrivate && TEXT_PARAM.containsMatchIn(it.params) && !TYPED_PARAM.containsMatchIn(it.params) && topLevelParamCount(it.params) == m.parameterCount }

    private fun topLevelParamCount(params: String): Int {
        if (params.isBlank()) return 0
        var depth = 0
        var n = 1
        for (c in params) when (c) { '(', '<', '[' -> depth++; ')', '>', ']' -> depth--; ',' -> if (depth == 0) n++ }
        return if (params.trimEnd().endsWith(",")) n - 1 else n
    }

    @Test
    fun theMarkerIsAnErrorLevelOptInAndItsSourceCheckSeesAMarkedFunction() {
        // BINARY retention (lint's ExperimentalAnnotationRetention): the marker is read from source, not by reflection.
        val source = File(GuardKit.mainRoot, "utils/safelog/LegacyAlwaysOnLine.kt").readText()
        assertTrue(Regex("""@RequiresOptIn\(.*level = RequiresOptIn\.Level\.ERROR\)""").containsMatchIn(source))
        assertTrue(Regex("""@Retention\(AnnotationRetention\.BINARY\)""").containsMatchIn(source))
        val sample = "object X {\n    @LegacyAlwaysOnLine\n    fun record(c: Context, line: String) {}\n    @LegacyAlwaysOnLine private fun hid(l: String) {}\n    fun record(c: Context, line: SafeLine) {}\n}"
        assertEquals(listOf(MarkedFun("record", "c: Context, line: String", false), MarkedFun("hid", "l: String", true)), markedFuns(sample))
        assertEquals(emptyList<MarkedFun>(), markedFuns("object X { fun record(c: Context, line: String) {} }"))
    }

    @Test
    fun everyStringFormOfAWriteEntryPointIsMarked() {
        val unmarked = entryPoints.flatMap { (cls, names) ->
            methods(cls, names).filter { takesText(it) && !isMarkedText(cls, it) }.map { "$cls.${it.name}(${it.parameterTypes.joinToString { p -> p.simpleName }})" }
        }
        assertEquals("a String form of a write entry point lacks @LegacyAlwaysOnLine", emptyList<String>(), unmarked)
    }

    @Test
    fun everyEntryPointHasASafeLineForm() {
        val missing = entryPoints.flatMap { (cls, names) ->
            names.filter { "$cls.$it" !in noSafeLineFormYet }.filter { n -> methods(cls, setOf(n)).none { takesSafeLine(it) } }.map { "$cls.$it" }
        }
        assertEquals("an entry point has no SafeLine form", emptyList<String>(), missing)
        // A SafeLine form is never marked: it is the form to use.
        val markedSafe = entryPoints.flatMap { (cls, names) -> marked(cls).filter { it.name in names && TYPED_PARAM.containsMatchIn(it.params) }.map { "$cls.${it.name}" } }
        assertEquals(emptyList<String>(), markedSafe)
    }

    @Test
    fun theExceptionsAreRealEntryPointsWithAReason() {
        noSafeLineFormYet.forEach { (key, reason) ->
            val cls = key.substringBeforeLast('.')
            val name = key.substringAfterLast('.')
            assertTrue("$key is not a listed entry point", entryPoints[cls]?.contains(name) == true)
            assertTrue(key, reason.isNotBlank())
        }
    }

    @Test
    fun theStateQueueTakesNoText() {
        val postState = methods("com.baba.callvault.system.diagnostics.AlwaysOnWriter", setOf("postState"))
        assertTrue(postState.isNotEmpty())
        assertEquals(emptyList<String>(), postState.filter { takesText(it) }.map { it.toString() })
    }

    @Test
    fun theOnlyRawRequeueIsCalledFromTheTwoFilesThatOwnIt() {
        val writer = Class.forName("com.baba.callvault.system.diagnostics.AlwaysOnWriter")
        val requeue = writer.declaredMethods.filter { it.name.startsWith("repost") }
        assertEquals("exactly one re-queue of rendered text", 1, requeue.size)
        val callers = GuardKit.mainSources().filter { (_, s) -> Regex("""\brepost\s*\(""").containsMatchIn(GuardKit.clean(s).masked) }.map { it.first }.sorted()
        assertEquals(listOf("system/diagnostics/AlwaysOnFile.kt", "system/diagnostics/AlwaysOnWriter.kt"), callers)
    }

    // ---- the list is checked against the code (security review L3, F0b r2) ----

    /** Paths (relative to com/baba/callvault/) of the files that construct an always-on file or post a sink to the writer. */
    fun discoverSinkFiles(sources: List<Pair<String, String>>): Set<String> {
        val use = Regex("""\bAlwaysOnFile\s*\(|\bAlwaysOnWriter\s*\.\s*(?:post|submit)\s*\(""")
        return sources.filter { (_, s) -> use.containsMatchIn(GuardKit.clean(s).masked) }.map { it.first }.toSet()
    }

    private fun fileOf(cls: String) = cls.removePrefix("com.baba.callvault.").replace('.', '/') + ".kt"

    @Test
    fun everyClassThatWritesToTheAlwaysOnWriterIsAnEntryPointClass() {
        val listed = entryPoints.keys.map(::fileOf).toSet()
        val discovered = discoverSinkFiles(GuardKit.mainSources())
        assertTrue("the discovery found nothing: it is broken", discovered.size >= 3)
        assertEquals(
            "a class constructs an AlwaysOnFile or posts to AlwaysOnWriter but is not in entryPoints: it needs the marker on its String forms " +
                "and a SafeLine form (design §3), or an argued exception",
            emptySet<String>(), discovered - listed,
        )
        assertTrue("every listed class file exists", listed.all { File(GuardKit.mainRoot, it).isFile })
    }

    @Test
    fun theDiscoveryFindsANewSinkClass() {
        val q = '"'
        assertEquals(setOf("x/Mine.kt"), discoverSinkFiles(listOf("x/Mine.kt" to "object Mine { private val f = AlwaysOnFile(${q}mine.txt$q, 1, 2) }")))
        assertEquals(setOf("x/Post.kt"), discoverSinkFiles(listOf("x/Post.kt" to "fun f() { AlwaysOnWriter.post(1L, sink, line) }")))
        assertEquals(setOf("x/Sub.kt"), discoverSinkFiles(listOf("x/Sub.kt" to "fun f() { AlwaysOnWriter . submit(1L, sink, line) }")))
        assertEquals(emptySet<String>(), discoverSinkFiles(listOf("x/Quiet.kt" to "// AlwaysOnFile(x)\nval s = ${q}AlwaysOnWriter.post($q\nfun f() { CallEndLog.record(c, l) }")))
    }

    @Test
    fun everyMarkedMethodOfAnEntryPointClassIsAListedEntryPoint() {
        val strays = entryPoints.flatMap { (cls, names) -> marked(cls).filter { !it.isPrivate && it.name !in names }.map { "$cls.${it.name}" } }
        assertEquals("a String form carries the marker but its name is not an entry point of the list (add it, with its SafeLine form)", emptyList<String>(), strays)
    }
}
