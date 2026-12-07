/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.A11yHold
import com.baba.callvault.server.A11yUidAccess
import com.baba.callvault.server.A11yWord
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522: the recorder's lines come back typed, byte for byte, and anything else is not read as typed. */
class A11yHealthTextTest {
    private fun typed(text: String): String = A11yHealthText.parse(text)?.render() ?: error("not parsed: $text")

    @Test fun `every line the hold writes reads back as the same text`() {
        val access = object : A11yUidAccess {
            var list = mutableListOf(10320)
            override fun readDump() = "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n")
            override fun write(uids: List<Int>): Int { list = uids.toMutableList(); return 0 }
        }
        val h = A11yHold(access, { 0L })
        h.begin(); h.reassert(A11yWord.NEAR_SILENCED); h.markQuirk(); h.end()
        val lines = h.diagnostics().lines()
        assertTrue(lines.toString(), lines.size >= 3)
        for (l in lines) assertEquals(l, typed(l))
    }

    @Test fun `the own-uid, marker and root-host lines read back, and the root line is one of ours`() {
        listOf(
            SafeLine.of(V.RT_A11Y_OWN, Arg.code(A11yWord.LIST_ENTRY), Arg.uid(2000)),
            SafeLine.of(V.RT_A11Y_OWN, Arg.code(A11yWord.MARKER_FAILED), Arg.uid(2000)),
            SafeLine.of(V.RT_A11Y_ROOT),
        ).forEach { assertEquals(it.render(), typed(it.render())) }
        assertEquals(1, A11yHealthText.linesIn("x\nroot host, list not used\ny").size)
    }

    @Test fun `the call app, near and guard lines read back`() {
        listOf(
            SafeLine.of(V.RT_A11Y_CALLAPP, Arg.code(A11yWord.APPEARED), Arg.uid(10417), Arg.status(1), Arg.code(A11yWord.TRUE)),
            SafeLine.of(V.RT_A11Y_NEAR, Arg.code(A11yWord.FALSE)),
            SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.GUARD_REOPENED), Arg.uid(10500)),
        ).forEach { assertEquals(it.render(), typed(it.render())) }
    }

    @Test fun `an unknown word or a shape that is not ours is not typed`() {
        assertNull(A11yHealthText.parse("VoIP a11y SET (NOT_A_WORD): before=[] wrote=true after=[2000] result=ON"))
        assertNull(A11yHealthText.parse("VoIP a11y something else entirely"))
        assertNull(A11yHealthText.parse("app-call mic path: A11Y"))
    }

    @Test fun `the health text yields only our lines`() {
        val health = "VoIP sync summary x\napp-call mic path: A11Y (LIST_CONFIRMED)\nVoIP mic muted by the call app at 5ms\nVoIP a11y near capture silenced=FALSE"
        assertEquals(2, A11yHealthText.linesIn(health).size)
    }

    @Test fun `64 KB of garbage cannot make a parse run long`() {
        val junk = "VoIP a11y SET (" + "A".repeat(65_536)
        val t0 = System.nanoTime()
        assertNull(A11yHealthText.parse(junk))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 500)
    }
}
