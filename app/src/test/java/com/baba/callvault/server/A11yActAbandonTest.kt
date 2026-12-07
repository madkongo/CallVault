/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.VoipCallCandidates.RawCap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522 round 3b: a suspension in the middle of an act abandons the act; the guard is not dead after the resume. */
class A11yActAbandonTest {
    private var mayHold = true
    private var released = 0
    private val gaveUp = ArrayList<Int>()

    /** The re-assert's own read suspends the capture (a carrier call came in) and fails. */
    private val access = object : A11yUidAccess {
        var armed = false
        private var list = listOf(10320)
        override fun readDump(): String? { if (armed) { mayHold = false; return null }; return "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n") }
        override fun write(uids: List<Int>): Int { list = uids; return 0 }
    }
    private val kit = NearGuardKit(
        A11yHold(access, { 0L }), { listOf(RawCap(10500, 1, true, true)) }, { 10500 }, { false },
        { released++ }, { true }, { gaveUp += it }, mayHold = { mayHold }, hasNear = { true },
    )

    @Test fun `a suspension inside the act abandons it and the guard still acts after the resume`() {
        kit.hold.begin()
        access.armed = true
        assertTrue(kit.near.tick(1_000) { null })
        assertTrue("no give-up for a suspension", gaveUp.isEmpty())
        assertEquals(1, released)
        mayHold = true; access.armed = false
        assertTrue("the guard is alive after the resume", kit.near.tick(2_500) { null })
        assertEquals(2, released)
        assertFalse(kit.guard.isGivenUp)
        assertTrue(kit.hold.diagnostics(), kit.hold.diagnostics().contains("guard act abandoned: suspended"))
    }
}
