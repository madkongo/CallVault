/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

/**
 * Everything the user typed, picked, selected or marked on the waiting-calls screen, as one immutable value saved across a rotation
 * and the app-lock swap ([encode]/[decode]). [marks] are the Deletes waiting out their Undo ([WaitingListModel]); [confirm] is the
 * set a "Delete N?" confirmation was opened for, pinned so the confirmation acts on exactly what it named.
 */
internal data class WaitlistUi(
    val view: WaitView = WaitView(),
    val selected: Set<String> = emptySet(),
    val marks: WaitingListModel = WaitingListModel(),
    val confirm: BulkTarget? = null,
) {
    fun encode(): ArrayList<String> {
        val out = ArrayList<String>()
        out += "q|${view.query}"
        out += "f|${view.filter.name}"
        out += "s|${view.sort.name}"
        selected.forEach { out += "x|$it" }
        marks.encode().forEach { out += "m|$it" }
        confirm?.let { c ->
            out += "k|${c.scope.name}"
            out += "p|${c.spared}"
            out += "e|${c.engaged}"
            c.names.forEach { out += "c|$it" }
        }
        return out
    }

    companion object {
        fun decode(lines: List<String>): WaitlistUi {
            var query = ""
            var filter = WaitFilter.ALL
            var sort = WaitSort.NEWEST
            val selected = LinkedHashSet<String>()
            val marks = ArrayList<String>()
            var scope: BulkScope? = null
            var spared = 0
            var engaged = 0
            val confirmNames = ArrayList<String>()
            for (line in lines) {
                val value = line.substringAfter('|', "")
                when (line.substringBefore('|')) {
                    "q" -> query = value
                    "f" -> filter = WaitFilter.entries.firstOrNull { it.name == value } ?: WaitFilter.ALL
                    "s" -> sort = WaitSort.entries.firstOrNull { it.name == value } ?: WaitSort.NEWEST
                    "x" -> if (value.isNotEmpty()) selected += value
                    "m" -> marks += value
                    "k" -> scope = BulkScope.entries.firstOrNull { it.name == value }
                    "p" -> spared = value.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    "e" -> engaged = value.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    "c" -> if (value.isNotEmpty()) confirmNames += value
                }
            }
            val confirm = scope?.takeIf { confirmNames.isNotEmpty() }?.let { BulkTarget(confirmNames, it, spared, engaged) }
            return WaitlistUi(WaitView(query, filter, sort), selected, WaitingListModel.decode(marks), confirm)
        }
    }
}
