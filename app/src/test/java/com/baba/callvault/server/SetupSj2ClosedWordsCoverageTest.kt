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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #484 SJ2: two closed lists read their callers from the code, so no real caller can fall into the "not listed" word.
 * - [DropReasons]: every literal handed to `RecorderConnection.forceClear(...)` or `RecorderBackend.retireShizukuService(...)` is a listed reason.
 * - [ModeChangeTrigger]: every main file that asks for a mode switch has a class the list knows.
 */
class SetupSj2ClosedWordsCoverageTest {

    private val literalArg = Regex("""\b(?:forceClear|retireShizukuService)\(\s*"([^"$]*)"""")
    private val stringTemplateArg = Regex("""\b(?:forceClear|retireShizukuService)\(\s*"[^"]*\$""")
    private val decl = Regex("""(?m)^(?:(?:internal|private|public|data|open|abstract|sealed|enum)\s+)*(?:class|object)\s+(\w+)""")

    @Test
    fun `every literal drop reason in the code is in the list`() {
        val found = GuardKit.mainSources().flatMap { (path, src) -> literalArg.findAll(GuardKit.clean(src).code).map { path to it.groupValues[1] }.toList() }
        assertTrue("the scan found no caller, so it is broken: $found", found.size >= 4)
        val unlisted = found.filter { it.second !in DropReasons.knownTexts() }
        assertEquals("a reason passed as text that DropReasons does not list (it would print as unlisted)", emptyList<Pair<String, String>>(), unlisted)
    }

    @Test
    fun `no drop reason is built from a template string`() {
        val built = GuardKit.mainSources().filter { (_, src) -> stringTemplateArg.containsMatchIn(GuardKit.clean(src).code) }.map { it.first }
        assertEquals("a reason built with an interpolation would read as unlisted; use DropReasons' typed builders", emptyList<String>(), built)
    }

    @Test
    fun `every template of a known reason holds the text it lists`() {
        val templates = SetupLines.entries.filter { it.name.startsWith("DR_") && '{' !in it.text && it != SetupLines.DR_UNLISTED }
        assertEquals(templates.map { it.text }.toSet(), DropReasons.knownTexts())
    }

    @Test
    fun `every file that asks for a mode switch has a class the trigger list knows`() {
        val askers = GuardKit.mainSources().filter { (path, src) ->
            !path.startsWith("server/ModeSwitch") && Regex("""\bModeSwitchRunner\s*\.\s*(?:request|answerNotPaired|answerAfterFailure)\(""").containsMatchIn(src)
        }
        assertTrue("no asker was found, so the scan is broken", askers.size >= 3)
        for ((path, _) in askers) {
            val file = path.substringAfterLast('/').removeSuffix(".kt")
            assertTrue("$path asks for a mode switch and ModeChangeTrigger does not know $file", ModeChangeTrigger.of("${file}Kt.f") != ModeChangeTrigger.OTHER)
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
        assertEquals(ModeChangeTrigger.OTHER, ModeChangeTrigger.of("SomeTest.method"))
    }
}
