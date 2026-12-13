/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #569 r4, design §6.1: the always-on incident lines L1 to L4, their exact words, and the keyed room (three incidents). */
class DirectIncidentsTest {
    private val log = CaptureRecoveryLog { "test" }
    private val incidents = DirectIncidents(log)

    @Test
    fun `L1 and L2 say a death and its reopen in fixed words and numbers`() {
        val n = incidents.next()
        incidents.death(n, -6, 10_000L, "same", "error", free = false)
        incidents.reopen(n, 2, "open", "retrying", 1_200L)
        incidents.reopen(n, 3, "ok", "recovered", 2_400L, " ch=2>1")
        val text = log.drain()
        assertTrue(text, text.contains("direct death#1=code=-6(DEAD_OBJECT) at=10000 route=same kind=error free=no"))
        assertTrue(text, text.contains("direct reopen#1=attempts=3/5 last=ok outcome=recovered deadMs=2400 ch=2>1"))
        assertTrue("the reopen line replaced itself", Regex("direct reopen#1=").findAll(text).count() == 1)
    }

    @Test
    fun `L3 a hold is updated in place when it is released, and L1 is skipped`() {
        val n = incidents.next()
        incidents.hold(n, "error", "mode-refused(mode=3)", "kept", " at=22000")
        incidents.hold(n, "error", "mode-refused(mode=3)", "released", " after=4000 code=-6(DEAD_OBJECT)")
        val text = log.drain()
        assertTrue(text, text.contains("direct hold#1=kind=error gate=mode-refused(mode=3) outcome=released after=4000 code=-6(DEAD_OBJECT)"))
        assertFalse(text, text.contains("direct death#1"))
        assertEquals(1, Regex("direct hold#1=").findAll(text).count())
    }

    @Test
    fun `L4 a short gap says filled or unfilled with its reason`() {
        incidents.shortGap(incidents.next(), 5_000L, 900L, 820L, "")
        incidents.shortGap(incidents.next(), 9_000L, 1_500L, null, "late-encoder")
        val text = log.drain()
        assertTrue(text, text.contains("direct short gap#1=at=5000 lostMs=900 filledMs=820 same-record"))
        assertTrue(text, text.contains("direct short gap#2=at=9000 lostMs=1500 outcome=unfilled gate=late-encoder"))
    }

    @Test
    fun `only the first three incidents are keyed, later ones are counted and never use the room of the mode and witness lines`() {
        repeat(6) { incidents.death(incidents.next(), -6, it * 1_000L, "same", "error", false) }
        assertEquals(6, incidents.count)
        assertEquals("incidents 4 to 6 are not keyed", 3, incidents.notKeyed)
        log.noteKeyed("direct mode", "read=slow")
        log.noteKeyed("direct witness", "managed=true")
        val text = log.drain()
        assertTrue(text, text.contains("direct death#3") && !text.contains("direct death#4"))
        assertTrue(text, text.contains("direct mode=") && text.contains("direct witness="))
        assertFalse("nothing was dropped from the room", text.contains("more)"))
    }

    @Test
    fun `the worst case of three incidents with two lines each, and both mode lines, fits the keyed room`() {
        repeat(3) { val n = incidents.next(); incidents.death(n, -6, 1L, "changed", "zero", true); incidents.reopen(n, 5, "gate(call-ended)", "ended", 9_999L, " new-call=unknown") }
        log.noteKeyed("direct mode", "x"); log.noteKeyed("direct witness", "y")
        assertFalse(log.drain().contains("more)"))
    }
}
