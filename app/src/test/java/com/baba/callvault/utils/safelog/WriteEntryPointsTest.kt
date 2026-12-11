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
 * always-on files. The methods are read from the COMPILED classes:
 * - no non-private method of an entry point takes a String or CharSequence (BabApps #484, F-end: the String forms are gone);
 * - every entry point that has a String form also has a form that takes a [SafeLine] (a listed exception names the group
 *   that adds it, and why it is not here yet);
 * - the state queue's `postState` takes no text at all (it carries durable state, not log text);
 * - the one internal re-queue of already-rendered text is called from the two files that own it.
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
        "com.baba.callvault.utils.SetupJournal" to setOf("write", "reopenForNewSetup"),
    )

    /** Entry points whose SafeLine form is another job's (reason). Their String forms are marked all the same. */
    private val noSafeLineFormYet = mapOf(
        "com.baba.callvault.system.diagnostics.AlwaysOnWriter.postState" to "carries durable state, not log text (design §3)",
    )

    private fun methods(cls: String, names: Set<String>): List<Method> =
        Class.forName(cls).declaredMethods.filter { it.name in names && !it.isSynthetic && !Modifier.isPrivate(it.modifiers) }

    /** A raw text form: a String or CharSequence parameter and no typed (Arg or SafeLine) one beside it (timedProbe's name is checked inside). */
    private fun takesText(m: Method) = m.parameterTypes.any { it == String::class.java || it == CharSequence::class.java } && !takesSafeLine(m)

    private fun takesSafeLine(m: Method) = m.parameterTypes.any { it == SafeLine::class.java || it == Arg::class.java }

    @Test
    fun noWriteEntryPointTakesRawText() {
        val raw = entryPoints.flatMap { (cls, names) ->
            methods(cls, names).filter { takesText(it) }.map { "$cls.${it.name}(${it.parameterTypes.joinToString { p -> p.simpleName }})" }
        }
        assertEquals("a write entry point takes a String: pass a SafeLine (BabApps #484, F-end)", emptyList<String>(), raw)
    }

    // ---- no text parameter at any visibility (review L1) ----

    /** A parameter that carries text: String, CharSequence, or a `() -> String` supplier. */
    private fun isTextParam(m: Method, i: Int): Boolean {
        val t = m.parameterTypes[i]
        if (t == String::class.java || t == CharSequence::class.java) return true
        if (t != Function0::class.java) return false
        val g = m.genericParameterTypes[i] as? java.lang.reflect.ParameterizedType ?: return false
        val ret = g.actualTypeArguments.firstOrNull()?.let { if (it is java.lang.reflect.WildcardType) it.upperBounds.firstOrNull() ?: it.lowerBounds.firstOrNull() else it }
        return ret == String::class.java || ret == CharSequence::class.java
    }

    /** "Class.name(params)" for every declared NON-PRIVATE method (public, internal, protected, package, synthetic bridges; a private writer cannot be reached from outside; mangled and `$default` names folded) with a text parameter. */
    fun textTakingMethods(cls: Class<*>): List<String> =
        cls.declaredMethods
            .filter { m -> !Modifier.isPrivate(m.modifiers) && m.parameterTypes.indices.any { isTextParam(m, it) } }
            .map { m -> "${cls.name}.${m.name.substringBefore('$')}(${m.parameterTypes.joinToString { p -> p.simpleName }})" }
            .distinct().sorted()

    /** The few methods that may take text, each with the reason. Keep it as small as possible. */
    private val mayTakeText: Map<String, String> = mapOf(
        "com.baba.callvault.system.diagnostics.CallEndLog.capturePath(String, String, String, String)" to "builds a SafeLine from tag constants (mode/source/codec); returns the line, does not write",
        "com.baba.callvault.system.diagnostics.CallEndLog.catalogStart(String, long)" to "builder: recording name goes through Arg.recording; returns a SafeLine",
        "com.baba.callvault.system.diagnostics.CallEndLog.catalogEnd(String, long, long, Throwable)" to "builder: recording name goes through Arg.recording; returns a SafeLine",
        "com.baba.callvault.system.diagnostics.CallEndLog.slowRowProbe(String, long, long, long)" to "builder: recording name goes through Arg.recording; returns a SafeLine?",
        "com.baba.callvault.system.diagnostics.CallEndLog.startFailed(Throwable, boolean, String)" to "builder: the adbd word is a closed state label; returns a SafeLine",
        "com.baba.callvault.system.diagnostics.CallEndLog.probeStart(Arg, String)" to "builder: the name goes through Arg.recording; returns a SafeLine",
        "com.baba.callvault.system.diagnostics.CallEndLog.probeEnd(Arg, String, long, long)" to "builder: the name goes through Arg.recording; returns a SafeLine",
        "com.baba.callvault.system.diagnostics.CallEndLog.timedProbe(Context, Arg, String, Function0)" to "entry point: the name goes through Arg.recording, the block returns a Long, not text",
        "com.baba.callvault.system.diagnostics.CallEndLog.safeName(String)" to "pure function: reduces a recording name to its safe form; writes nothing",
        "com.baba.callvault.system.diagnostics.CallEndLog.singleLine(String)" to "pure formatter: replaces line breaks; writes nothing",
        "com.baba.callvault.system.diagnostics.AlwaysOnWriter.lane(String, int)" to "lane label constant at start-up, not log text",
        "com.baba.callvault.system.diagnostics.AlwaysOnWriter.noteFailure(String, Throwable)" to "failure kind is a closed label; the throwable's message is dropped",
        "com.baba.callvault.system.diagnostics.AlwaysOnWriter.repost(long, Sink, String, Lane)" to "the one re-queue of already-rendered text (checked by theOnlyRawRequeueIsCalledFromTheTwoFilesThatOwnIt)",
        "com.baba.callvault.system.diagnostics.AlwaysOnFile.access(String)" to "synthetic accessor of a private member; reachable only from its own class",
        "com.baba.callvault.system.storage.DriveCopyJournal.merge(String, String)" to "reader: merges two already-written journal texts for the report",
        "com.baba.callvault.utils.SetupJournal.isSealed(String)" to "reader: inspects stored journal text; writes nothing",
        "com.baba.callvault.utils.SetupJournal.trimForReopen(String, int)" to "trims stored journal text on reopen; text came from the journal itself",
    )

    @Test
    fun noMethodOfASinkClassTakesTextAtAnyVisibility() {
        val found = entryPoints.keys.flatMap { textTakingMethods(Class.forName(it)) }.toSet()
        assertEquals(
            "a sink class method takes a String, CharSequence or () -> String (any name, any visibility): pass a SafeLine, or list it in mayTakeText with a reason",
            emptySet<String>(), found - mayTakeText.keys,
        )
        assertTrue("an mayTakeText entry no longer exists: remove it", found.containsAll(mayTakeText.keys))
        assertTrue(mayTakeText.values.all { it.isNotBlank() })
    }

    @Test
    fun theWideCheckTripsOnAPublicAnInternalAndAMixedMethod() {
        val found = textTakingMethods(WideSample::class.java).map { it.substringAfterLast('.').substringBefore('(') }.toSet()
        assertEquals(setOf("publicText", "internalText", "mixed", "supplied", "withDefault"), found)
        assertTrue("a private text method is not an entry point", "hidden" !in found)
        assertEquals(emptyList<String>(), textTakingMethods(WideCleanSample::class.java))
    }

    @Test
    fun everyEntryPointHasASafeLineForm() {
        val missing = entryPoints.flatMap { (cls, names) ->
            names.filter { "$cls.$it" !in noSafeLineFormYet }.filter { n -> methods(cls, setOf(n)).none { takesSafeLine(it) } }.map { "$cls.$it" }
        }
        assertEquals("an entry point has no SafeLine form", emptyList<String>(), missing)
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
            "a class constructs an AlwaysOnFile or posts to AlwaysOnWriter but is not in entryPoints: it needs a SafeLine form (design §3), or an argued exception",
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
}

/** Must-trip fixture for [WriteEntryPointsTest]: text parameters at every visibility and shape. */
class WideSample {
    fun publicText(s: String) = s
    internal fun internalText(s: String) = s
    fun mixed(line: SafeLine, extra: String) = "$line$extra"
    fun supplied(f: () -> String) = f()
    fun withDefault(s: String = "x") = s
    private fun hidden(s: String) = s
}

/** Must-pass fixture: typed parameters only. */
class WideCleanSample {
    fun typed(line: SafeLine) = line
    internal fun typedInternal(line: SafeLine, n: Int) = "$line$n"
}
