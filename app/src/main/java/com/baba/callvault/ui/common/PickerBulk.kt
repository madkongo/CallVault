/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

/**
 * What the contact picker's "Select all" / "Unselect all" button acts on (N2-025, G09-C design 4): the contacts the search
 * shows. Pure. A selection made earlier and now hidden by the search is never touched.
 */
object PickerBulk {

    /** The contacts the picker shows for [query]: a name or a number contains it, ignoring case. A blank query shows all. */
    fun shown(contacts: List<ContactEntry>, query: String): List<ContactEntry> =
        if (query.isBlank()) contacts
        else contacts.filter { it.name.contains(query, ignoreCase = true) || it.number.contains(query) }

    /** True when there is at least one shown number, and every one of them is selected. */
    fun allShownSelected(selected: Collection<String>, shown: List<String>): Boolean {
        if (shown.isEmpty()) return false
        val selectedSet = selected.toHashSet()
        return shown.all { it in selectedSet }
    }

    /** The button is enabled only when something is shown. */
    fun canToggle(shown: List<String>): Boolean = shown.isNotEmpty()

    /**
     * The selection after a tap: every shown number is removed when all of them were selected, otherwise the missing ones are
     * added. Returns a new list; hidden selections keep their place. Nothing shown means no change.
     */
    fun toggle(selected: List<String>, shown: List<String>): List<String> {
        if (shown.isEmpty()) return selected
        if (allShownSelected(selected, shown)) {
            val remove = shown.toHashSet()
            return selected.filterNot { it in remove }
        }
        val have = selected.toHashSet()
        return selected + shown.filter { it !in have }
    }
}
