/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3-G05 §2.1 (N2-039, CH04's root fix scoped to the switch): the two screens that start a mode switch hand it to ModeSwitchRunner.
 * Neither may run `RecorderBackend.completeSwitch` itself (on a screen scope a rotation drops it and frees the toggle) nor hold the
 * switch's result in a plain `remember` (the dialog is lost on rotation).
 */
class ModeSwitchOwnerGuardTest {

    object Scanner {
        private val direct = Regex("""\bRecorderBackend\s*\.\s*completeSwitch\s*\(""")
        private val heldResult = Regex("""\bremember\s*\{\s*mutableStateOf\s*<\s*ModeSwitchResult\b""")

        fun scan(src: String): Int {
            val cl = GuardKit.clean(src).code
            return direct.findAll(cl).count() + heldResult.findAll(cl).count()
        }
    }

    private val screens = listOf("ui/screens/PrivilegedModeSubSection.kt", "ui/screens/PermissionsScreen.kt")

    @Test
    fun theSwitchScreensHandTheSwitchToTheRunner() {
        for (path in screens) {
            val file = File(GuardKit.mainRoot, path)
            assertTrue("missing $path", file.exists())
            assertEquals("$path runs or holds the switch itself (W3-G05 §2.1)", 0, Scanner.scan(file.readText()))
        }
    }

    @Test
    fun theScannerTripsOnTheOldShape() {
        assertEquals(1, Scanner.scan("var r by remember { mutableStateOf<ModeSwitchResult?>(null) }"))
        assertEquals(1, Scanner.scan("val o = withContext(Dispatchers.IO) { RecorderBackend.completeSwitch(context, target) }"))
        assertEquals(0, Scanner.scan("// RecorderBackend.completeSwitch(context, target) in a comment"))
        assertEquals(0, Scanner.scan("ModeSwitchRunner.request(context, target)"))
    }
}
