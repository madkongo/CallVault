/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.testing.SharedStateReset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Repair round 2, finding 2: a delivery the recorder holds or refuses leaves a words-only cause the launcher reads back when no binder came. */
class HeldCauseTest {

    @Before fun setUp() { SharedStateReset.resetAll() }
    @After fun tearDown() { SharedStateReset.resetAll() }

    @Test fun `a held delivery leaves its cause word for the launcher`() {
        val told = mutableListOf<HeldCause.Word>()
        DeliveryGuard.onHeld = { told += it }
        assertFalse(DeliveryGuard.apply(DeliveryPackageCheck.Decision(false, DeliveryPackageCheck.Why.CANNOT_PROVE)))
        assertFalse(DeliveryGuard.apply(DeliveryPackageCheck.Decision(false, DeliveryPackageCheck.Why.WRONG_KEY)))
        assertFalse(DeliveryGuard.apply(DeliveryPackageCheck.Decision(false, DeliveryPackageCheck.Why.ANOTHER_PACKAGE)))
        assertEquals(listOf(HeldCause.Word.CANNOT_PROVE, HeldCause.Word.WRONG_KEY, HeldCause.Word.ANOTHER_PACKAGE), told)
    }

    @Test fun `a delivery that goes ahead leaves no cause`() {
        val told = mutableListOf<HeldCause.Word>()
        DeliveryGuard.onHeld = { told += it }
        assertTrue(DeliveryGuard.apply(DeliveryPackageCheck.Decision(true)))
        assertTrue(told.isEmpty())
    }

    @Test fun `the recorder writes the word to a file named by its own pid and start ticks`() {
        val written = mutableListOf<Pair<String, String>>()
        HeldCause.note(HeldCause.Word.WRONG_KEY, pid = 321, ticks = 99L) { path, text -> written += path to text }
        assertEquals(listOf(HeldCause.pathFor(321, 99L) to "wrong_key"), written)
        assertTrue(HeldCause.pathFor(321, 99L) != HeldCause.pathFor(321, 100L))
    }

    @Test fun `a launch that printed its pid and got no binder reads the cause back`() {
        var command: String? = null
        val word = HeldCause.afterNoBinder(LaunchMarkers.Pid(321, 99L)) { command = it; "wrong_key\n" }
        assertEquals(HeldCause.Word.WRONG_KEY, word)
        assertTrue(command!!.contains(HeldCause.pathFor(321, 99L)))
    }

    @Test fun `no pid line means nothing is read`() {
        var read = false
        assertNull(HeldCause.afterNoBinder(null) { read = true; "wrong_key" })
        assertFalse(read)
    }

    @Test fun `text that is not a known word is nothing, never guessed or passed on`() {
        assertNull(HeldCause.afterNoBinder(LaunchMarkers.Pid(1, 1)) { "com.evil.pkg secret" })
        assertNull(HeldCause.afterNoBinder(LaunchMarkers.Pid(1, 1)) { null })
        assertNull(HeldCause.afterNoBinder(LaunchMarkers.Pid(1, 1)) { "" })
    }
}
