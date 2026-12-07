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

/** BabApps #522: the app's accessibility-change request, and what the give-up does to the path and the re-takes. */
class NearGuardKitTest {
    private class Fake(var list: MutableList<Int>) : A11yUidAccess {
        override fun readDump(): String = if (list.isEmpty()) "\tAccessibility UIDs: No UIDs present." else
            "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n")
        override fun write(uids: List<Int>): Int { list = uids.toMutableList(); return 0 }
    }

    private val fake = Fake(mutableListOf())
    private val gaveUp = ArrayList<Int>()
    private var released = 0
    private var reopened = 0
    private val kit = NearGuardKit(
        A11yHold(fake, { 0L }), { listOf(RawCap(10500, 1, true, true)) }, { 10500 }, { false },
        { released++ }, { reopened++; true }, { gaveUp += it },
    )

    @Test fun `a change that took our uid off the list puts it back and asks for one re-take that stays until it is made`() {
        kit.hold.begin()
        fake.list = mutableListOf(10187) // AudioService rewrote the list
        kit.hold.onAppChange(setOf(10187))
        assertEquals(listOf(10187, 2000), fake.list)
        assertTrue(kit.peekRetakeRequest(5_000L))
        assertTrue("a request that was not made is not dropped by looking at it", kit.peekRetakeRequest(5_001L))
        kit.clearRetakeRequest()
        assertFalse(kit.peekRetakeRequest(5_002L))
    }

    @Test fun `a re-take request that is not made within the time limit expires, said in the log`() {
        kit.hold.begin()
        fake.list = mutableListOf(10187)
        kit.hold.onAppChange(setOf(10187))
        assertFalse(kit.peekRetakeRequest(NearGuardKit.REQUEST_TTL_MS + 1))
        assertTrue(kit.hold.diagnostics().contains("RETAKE_EXPIRED"))
    }

    @Test fun `a change that left our uid on the list writes nothing and asks for no re-take`() {
        kit.hold.begin()
        kit.hold.onAppChange(null)
        assertFalse(kit.peekRetakeRequest(5_000L))
    }

    @Test fun `a list that cannot be read asks for no re-take`() {
        val unreadable = object : A11yUidAccess { override fun readDump(): String? = null; override fun write(uids: List<Int>) = 0 }
        val k = NearGuardKit(A11yHold(unreadable, { 0L }), { null }, { 10500 }, { false }, {}, { true }, {})
        k.hold.onAppChange(null)
        assertFalse(k.peekRetakeRequest(1L))
    }

    @Test fun `the give-up cause is the real one`() {
        kit.hold.begin(); kit.giveUp(10500)
        assertEquals(A11yWord.QUIRK, kit.giveUpCause)
        val noStore = object : A11yUidAccess { override fun readDump() = "\tAccessibility UIDs: No UIDs present."; override fun write(uids: List<Int>) = 0 }
        val k = NearGuardKit(A11yHold(noStore, { 0L }), { null }, { 10500 }, { false }, {}, { true }, {})
        k.hold.begin(); k.giveUp(10500)
        assertEquals(A11yWord.NO_LIST, k.giveUpCause)
    }

    @Test fun `giving up with the list confirmed marks the quirk, stops the re-takes and ends the recording`() {
        kit.hold.begin()
        kit.giveUp(10500)
        assertEquals(MicPath.QUIRK, kit.hold.path)
        assertTrue(kit.hold.retakesStopped)
        assertEquals(listOf(10500), gaveUp)
        assertTrue(kit.hold.diagnostics().contains("VoIP a11y guard: GUARD_GAVE_UP (call app uid 10500)"))
    }

    @Test fun `giving up on the no-list path keeps that path and its reason`() {
        val noStore = object : A11yUidAccess { override fun readDump() = "\tAccessibility UIDs: No UIDs present."; override fun write(uids: List<Int>) = 0 }
        val k = NearGuardKit(A11yHold(noStore, { 0L }), { null }, { 10500 }, { false }, {}, { true }, { gaveUp += it })
        k.hold.begin()
        k.giveUp(10500)
        assertEquals(A11yWord.NO_LIST, k.hold.path.path)
        assertTrue(k.hold.retakesStopped)
    }

    @Test fun `the guard through the kit - a silenced call app is released, the list re-asserted and our near re-opened`() {
        kit.hold.begin()
        assertTrue(kit.near.tick(1_000) { null })
        assertEquals(1, released)
        assertEquals(1, reopened)
        assertTrue(gaveUp.isEmpty())
    }
}
