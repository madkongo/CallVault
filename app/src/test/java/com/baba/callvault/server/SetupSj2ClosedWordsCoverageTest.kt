/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.guards.GuardKit
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #484 SJ2: two closed lists read their callers from the code, so no real caller can fall into the "not listed" word.
 * - [DropReasons]: every literal handed to `RecorderConnection.forceClear(...)` or `RecorderBackend.retireShizukuService(...)` is a listed reason.
 * - [ModeChangeTrigger]: every main file that asks for a mode switch has a class the list knows.
 */
class SetupSj2ClosedWordsCoverageTest {

    private val decl = Regex("""(?m)^(?:(?:internal|private|public|data|open|abstract|sealed|enum)\s+)*(?:class|object)\s+(\w+)""")
    private val call = Regex("""\b(?:forceClear|retireShizukuService)\s*\(""")

    /** The first argument of every `forceClear(` / `retireShizukuService(` call in [src] (declarations excluded). */
    fun reasonArgs(src: String): List<String> {
        val cl = GuardKit.clean(src)
        return call.findAll(cl.masked).mapNotNull { m ->
            if (cl.code.substring(maxOf(0, m.range.first - 4), m.range.first).trim().endsWith("fun")) return@mapNotNull null
            val open = m.range.last
            val close = GuardKit.matching(cl.masked, open)
            if (close < 0) return@mapNotNull null
            val args = cl.code.substring(open + 1, close)
            var depth = 0
            val end = args.indices.firstOrNull { i -> when (args[i]) { '(', '[', '{' -> { depth++; false }; ')', ']', '}' -> { depth--; false }; ',' -> depth == 0; else -> false } } ?: args.length
            args.substring(0, end).trim()
        }.toList()
    }

    /** A reason is `DropReasons.<builder>(...)` (qualified or not), or - in RecorderBackend only - the typed `reason` it was handed. */
    fun isClosed(arg: String, path: String): Boolean =
        Regex("""^(?:com\.baba\.callvault\.server\.)?DropReasons\.\w+\([^"]*\)$""").matches(arg) ||
            (path == "server/RecorderBackend.kt" && arg == "reason")

    @Test
    fun `every drop reason in the code is a closed builder, never text or a computed value`() {
        val found = GuardKit.mainSources().flatMap { (path, src) -> reasonArgs(src).map { path to it } }
        assertTrue("the scan found no caller, so it is broken: $found", found.size >= 8)
        val open = found.filter { !isClosed(it.second, it.first) }
        assertEquals("a reason that is text or computed (use a DropReasons builder)", emptyList<Pair<String, String>>(), open)
    }

    @Test
    fun `the check trips on a literal, an interpolation and a computed reason`() {
        for (bad in listOf("RecorderConnection.forceClear(\"it died\")", "RecorderConnection.forceClear(\"it \$x\")", "RecorderBackend.retireShizukuService(why(x))", "forceClear(DropReasons.x(\"free\"))")) {
            val args = reasonArgs("fun f() { $bad }")
            assertEquals(bad, 1, args.size)
            assertTrue(bad, !isClosed(args.single(), "server/X.kt"))
        }
        val ok = reasonArgs("fun f() { RecorderConnection.forceClear(DropReasons.userStopped()); retireShizukuService(com.baba.callvault.server.DropReasons.micStayedOn(), host = h) }")
        assertEquals(2, ok.size)
        assertTrue(ok.all { isClosed(it, "server/X.kt") })
    }

    @Test
    fun `no drop reason template is a free word`() {
        val drops = SetupLines.entries.filter { it.name.startsWith("DR_") }
        assertEquals(10, drops.size)
        assertTrue(drops.none { it.name.contains("UNLISTED") || it.name.contains("OTHER") })
    }

    @Test
    fun `every file that asks for a mode switch has a class the trigger list knows`() {
        val askers = GuardKit.mainSources().filter { (path, src) ->
            !path.startsWith("server/ModeSwitch") && Regex("""\bModeSwitchRunner\s*\.\s*(?:request|answerNotPaired|answerAfterFailure)\(""").containsMatchIn(src)
        }
        assertTrue("no asker was found, so the scan is broken", askers.size >= 3)
        for ((path, _) in askers) {
            val file = path.substringAfterLast('/').removeSuffix(".kt")
            assertTrue("$path asks for a mode switch and ModeChangeTrigger does not know $file", ModeChangeTrigger.of("${file}Kt.f") != null)
        }
    }

    @Test
    fun `every constant names a class of ours`() {
        val names = GuardKit.mainSources().flatMap { (path, src) -> decl.findAll(src).map { it.groupValues[1] } + path.substringAfterLast('/').removeSuffix(".kt") }.toSet()
        for (c in ModeChangeTrigger.entries.filter { it.cls.isNotEmpty() }) assertTrue("${c.name} names ${c.cls}", c.cls in names)
    }

    @Test
    fun `a screen's file class, its lambdas and a stranger fold as the list says`() {
        assertEquals(ModeChangeTrigger.PERMISSIONS_SCREEN, ModeChangeTrigger.of("PermissionsScreenKt.PermissionsContent\$startSwitch"))
        assertEquals(ModeChangeTrigger.PRIVILEGED_MODE_SUB_SECTION, ModeChangeTrigger.of("PrivilegedModeSubSectionKt\$PrivilegedModeSubSection\$1\$2.invoke"))
        assertEquals(ModeChangeTrigger.MODE_SWITCH_DIALOG, ModeChangeTrigger.of("ModeSwitchDialogKt\$ModeSwitchHost\$1.invoke"))
        assertEquals(ModeChangeTrigger.UNKNOWN, ModeChangeTrigger.of("unknown"))
        assertNull(ModeChangeTrigger.of("SomeTest.method"))
    }
}
