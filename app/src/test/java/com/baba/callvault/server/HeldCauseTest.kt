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

    @Test fun `a call that already ended does not spend a shell command on the cause`() {
        var read = false
        assertNull(HeldCause.afterNoBinder(LaunchMarkers.Pid(321, 99L), stopped = { true }) { read = true; "wrong_key" })
        assertFalse("the cause read waits for a launch nobody needs", read)
    }

    @Test fun `a stop that cannot be read counts as not stopped, so the cause is still read`() {
        assertEquals(HeldCause.Word.WRONG_KEY, HeldCause.afterNoBinder(LaunchMarkers.Pid(1, 2L), stopped = { error("unreadable") }) { "wrong_key" })
    }

    @Test fun `the next start deletes the cause files of gone recorders and nothing else`() {
        val deleted = mutableListOf<String>()
        val names = listOf("cv_held_321_99", "cv_held_5_6", "cv_held_x_1", "other_file", "cv_held_321_99.bak")
        val r = HeldCause.clearLeftovers({ names }, { deleted += it }, { _, _ -> false })
        assertEquals(listOf("cv_held_321_99", "cv_held_5_6").map { "/data/local/tmp/$it" }, deleted)
        assertEquals(HeldCause.Cleared(2, 0), r)
    }

    @Test fun `a file of a recorder that still runs is kept for its launcher`() {
        val deleted = mutableListOf<String>()
        val r = HeldCause.clearLeftovers({ listOf("cv_held_10_100", "cv_held_20_200") }, { deleted += it }, { pid, _ -> pid == 10 })
        assertEquals(listOf("/data/local/tmp/cv_held_20_200"), deleted)
        assertEquals(HeldCause.Cleared(1, 1), r)
    }

    @Test fun `a file whose owner cannot be told is kept`() {
        val deleted = mutableListOf<String>()
        val r = HeldCause.clearLeftovers({ listOf("cv_held_10_100", "cv_held_20_200") }, { deleted += it }, { pid, _ -> if (pid == 10) null else error("denied") })
        assertTrue(deleted.isEmpty())
        assertEquals(HeldCause.Cleared(0, 2), r)
    }

    @Test fun `an unreadable folder deletes nothing and does not throw`() {
        val deleted = mutableListOf<String>()
        HeldCause.clearLeftovers({ null }, { deleted += it }, { _, _ -> false })
        HeldCause.clearLeftovers({ error("denied") }, { deleted += it }, { _, _ -> false })
        assertTrue(deleted.isEmpty())
    }

    @Test fun `one file that cannot be deleted does not stop the others`() {
        val deleted = mutableListOf<String>()
        HeldCause.clearLeftovers({ listOf("cv_held_1_1", "cv_held_2_2") }, { if (it.endsWith("1_1")) error("busy") else deleted += it }, { _, _ -> false })
        assertEquals(listOf("/data/local/tmp/cv_held_2_2"), deleted)
    }

    @Test fun `the real owner check calls a pid that does not exist gone`() {
        assertEquals(HeldCause.Cleared(1, 0), HeldCause.clearLeftovers({ listOf("cv_held_${Int.MAX_VALUE}_1") }))
    }

    @Test fun `the launcher gives the call's stop to the cause read and the recorder clears leftovers at start`() {
        val launcher = java.io.File("src/main/java/com/baba/callvault/server/RecorderServerLauncher.kt").readText()
        assertTrue(launcher.contains("HeldCause.afterNoBinder(keyState.pid(), BringUpDeadline.current())"))
        val server = java.io.File("src/main/java/com/baba/callvault/server/RecorderServer.kt").readText()
        assertTrue(server.contains("HeldCause.clearLeftovers()"))
    }
}
