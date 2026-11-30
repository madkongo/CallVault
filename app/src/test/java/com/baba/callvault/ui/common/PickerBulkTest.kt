/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import com.baba.callvault.ui.viewmodels.ContactPickerEdits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** N2-025: "Select all" / "Unselect all" act on the contacts the search shows, never on the hidden ones (G09-C, design 4). */
class PickerBulkTest {

    private val contacts = listOf(
        ContactEntry("Anna", "111", null),
        ContactEntry("Anton", "222", null),
        ContactEntry("Bob", "333", null),
        ContactEntry("Cleo", "444", null),
    )

    private fun shownFor(query: String) = PickerBulk.shown(contacts, query).map { it.number }

    @Test
    fun `no search and a tap selects every contact`() {
        val edits = ContactPickerEdits(emptySet())
        edits.toggleShown(shownFor(""))
        assertEquals(setOf("111", "222", "333", "444"), edits.ticks.toSet())
    }

    @Test
    fun `no search and every contact selected, a tap clears them all`() {
        val edits = ContactPickerEdits(setOf("111", "222", "333", "444"))
        edits.toggleShown(shownFor(""))
        assertTrue(edits.ticks.isEmpty())
    }

    @Test
    fun `a search showing two adds those two and leaves the hidden ones alone`() {
        val edits = ContactPickerEdits(setOf("333"))
        edits.toggleShown(shownFor("an"))
        assertEquals(listOf("111", "222"), shownFor("an"))
        assertEquals(setOf("111", "222", "333"), edits.ticks.toSet())
    }

    @Test
    fun `a search whose shown rows are all selected removes only those, hidden selections stay`() {
        val edits = ContactPickerEdits(setOf("111", "222", "333"))
        edits.toggleShown(shownFor("an"))
        assertEquals(setOf("333"), edits.ticks.toSet())
    }

    @Test
    fun `a partly selected search adds the missing shown ones`() {
        val edits = ContactPickerEdits(setOf("111"))
        assertFalse(PickerBulk.allShownSelected(edits.ticks, shownFor("an")))
        edits.toggleShown(shownFor("an"))
        assertEquals(setOf("111", "222"), edits.ticks.toSet())
    }

    @Test
    fun `a search that matches nothing changes nothing and the button is off`() {
        val edits = ContactPickerEdits(setOf("333"))
        val shown = shownFor("zzz")
        assertTrue(shown.isEmpty())
        assertFalse(PickerBulk.canToggle(shown))
        assertFalse(PickerBulk.allShownSelected(edits.ticks, shown))
        edits.toggleShown(shown)
        assertEquals(setOf("333"), edits.ticks.toSet())
    }

    @Test
    fun `an empty contact list disables the button`() {
        assertFalse(PickerBulk.canToggle(PickerBulk.shown(emptyList(), "").map { it.number }))
    }

    @Test
    fun `search matches a name or a number, ignoring case`() {
        assertEquals(listOf("333"), shownFor("BOB"))
        assertEquals(listOf("444"), shownFor("44"))
    }
}
