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
import com.baba.callvault.server.PermAnswer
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
            SafeLine.of(V.RT_A11Y_CALLAPP, Arg.code(A11yWord.APPEARED), Arg.uid(10417), Arg.status(1), Arg.code(A11yWord.TRUE), Arg.ms(8_500)),
            SafeLine.of(V.RT_A11Y_NEAR, Arg.code(A11yWord.FALSE), Arg.ms(0)),
            SafeLine.of(V.RT_A11Y_NEAR_ROUTE, Arg.status(15), Arg.code(A11yWord.MIC_BACK), Arg.ms(2_000)),
            SafeLine.of(V.RT_A11Y_NEAR_ROUTE, Arg.status(-1), Arg.code(A11yWord.MIC_NONE), Arg.ms(4_000)),
            SafeLine.of(V.RT_A11Y_PERMS, Arg.code(PermAnswer.GRANTED), Arg.code(PermAnswer.NO_METHOD)),
            SafeLine.of(V.RT_A11Y_CAPPED, Arg.code(A11yWord.CAP_OTHER)),
            SafeLine.of(V.RT_A11Y_CALLAPP_ROUTE, Arg.uid(10417), Arg.status(15), Arg.code(A11yWord.MIC_BOTTOM), Arg.ms(300)),
            SafeLine.of(V.RT_A11Y_TRACK, Arg.code(A11yWord.FIRST_MUTE), Arg.uid(10417), Arg.status(7), Arg.code(A11yWord.TRUE), Arg.ms(8_000)),
            SafeLine.of(V.RT_A11Y_TRACKS, Arg.code(A11yWord.CALL_END), Arg.code(A11yWord.TRACKS_NO_ROWS), Arg.ms(9_000)),
            SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.GUARD_REOPENED), Arg.uid(10500)),
        ).forEach { assertEquals(it.render(), typed(it.render())) }
    }

    @Test fun `the guard line that says why the list was unreadable reads back`() {
        val line = SafeLine.of(V.RT_A11Y_GUARD_READ, Arg.code(A11yWord.CAPS_UNREADABLE), Arg.uid(10394), Arg.code(A11yWord.CAPS_BUSY), Arg.count(3), Arg.count(12))
        assertEquals("VoIP a11y guard: CAPS_UNREADABLE (call app uid 10394, read CAPS_BUSY, 3 unread since the last line, 12 in all)", line.render())
        assertEquals(line.render(), typed(line.render()))
    }

    @Test fun `the final guard line reads back`() {
        val line = SafeLine.of(V.RT_A11Y_GUARD_FINAL, Arg.code(A11yWord.CAPS_UNREADABLE), Arg.count(4), Arg.count(9))
        assertEquals("VoIP a11y guard: CAPS_UNREADABLE final: 4 unread since the last line, 9 in all", line.render())
        assertEquals(line.render(), typed(line.render()))
    }

    @Test fun `the debug copy of the health leaves out the lines the always-on log already carries`() {
        val health = "VoIP sync summary x\nVoIP a11y near capture silenced=FALSE at 0ms\nVoIP a11y guard: CAPS_UNREADABLE (call app uid 1, read CAPS_BUSY, 0 unread since the last line, 1 in all)\nfinish: id=1"
        assertEquals("VoIP sync summary x\nfinish: id=1\n(2 lines are in the call-end log)", A11yHealthText.withoutRecorded(health))
        assertEquals("nothing of ours", A11yHealthText.withoutRecorded("nothing of ours"))
    }

    @Test fun `an unknown word or a shape that is not ours is not typed`() {
        assertNull(A11yHealthText.parse("VoIP a11y SET (NOT_A_WORD): before=[] wrote=true after=[2000] result=ON"))
        assertNull(A11yHealthText.parse("VoIP a11y something else entirely"))
        assertNull(A11yHealthText.parse("app-call mic path: A11Y"))
    }

    @Test fun `the health text yields only our lines`() {
        val health = "VoIP sync summary x\napp-call mic path: A11Y (LIST_CONFIRMED)\nVoIP system mic mute turned on at 5ms\nVoIP a11y near capture silenced=FALSE at 0ms"
        assertEquals(2, A11yHealthText.linesIn(health).size)
    }

    @Test fun `64 KB of garbage cannot make a parse run long`() {
        val junk = "VoIP a11y SET (" + "A".repeat(65_536)
        val t0 = System.nanoTime()
        assertNull(A11yHealthText.parse(junk))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 500)
    }

    // ---- BabApps #523 ----

    private val other = SafeLine.of(V.RT_A11Y_OTHER, Arg.code(A11yWord.APPEARED), Arg.uid(10394), Arg.status(7), Arg.code(A11yWord.FALSE), Arg.code(A11yWord.TRUE), Arg.ms(1_200))

    @Test fun `an other-capture line reads back without a package when none is known`() {
        assertEquals(other.render(), typed(other.render()))
    }

    @Test fun `an other-capture line gets the package the app side resolves, a known calling app by name and any other hashed`() {
        val known = A11yHealthText.parse(other.render()) { "com.whatsapp" }!!.render()
        assertEquals("VoIP a11y other capture APPEARED: uid 10394 package com.whatsapp source 7 silenced=FALSE active=TRUE at 1200ms", known)
        val unknown = A11yHealthText.parse(other.render()) { "com.dana.private.app" }!!.render()
        assertTrue(unknown, !unknown.contains("dana") && unknown.contains("package "))
        assertEquals(other.render(), A11yHealthText.parse(other.render()) { throw IllegalStateException("no pm") }!!.render())
    }

    @Test fun `the new lines travel through the health text and the old, time-less shapes are not read as typed`() {
        val health = listOf(other.render(), "VoIP a11y shell permissions: capture-output=GRANTED concurrent-bypass=DENIED", "VoIP a11y near capture route: device type 15 mic MIC_BOTTOM at 0ms").joinToString("\n")
        assertEquals(3, A11yHealthText.linesIn(health).size)
        assertNull(A11yHealthText.parse("VoIP a11y near capture silenced=FALSE"))
        assertNull(A11yHealthText.parse("VoIP a11y near capture route: device type 15 mic SECRET at 0ms".replace("SECRET", "Dana")))
        assertNull(A11yHealthText.parse("VoIP a11y near capture route: device type 15 mic MIC_BOTTOM at 0ms".replace("MIC_BOTTOM", "SET")))
    }
}
