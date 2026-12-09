/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import com.baba.callvault.data.search.NumberSearch
import com.baba.callvault.utils.PhoneNumberManager

/** Which way a waiting call went; null on a row whose file name does not say. */
internal enum class WaitDirection { INCOMING, OUTGOING }

/** The filter chips of the waiting-calls screen. */
internal enum class WaitFilter { ALL, INCOMING, OUTGOING, NO_CONTACT }

/** The sort toggle; [next] is the order a tap moves to. */
internal enum class WaitSort {
    NEWEST, OLDEST, LONGEST, SHORTEST;

    fun next(): WaitSort = entries[(ordinal + 1) % entries.size]
}

/**
 * One waiting call as the screen shows it. [name] is the store key (the file name) and never shown. [who] is the contact or the app
 * caller's name, null when there is none ("No contact"); [number] the number from the file name; [app] the app a VoIP call was made in.
 * [decideAtMs] is when the unanswered check decides it, or null when nothing decides it unasked (Keep asking, or the freeze).
 */
internal data class WaitCall(
    val name: String,
    val who: String?,
    val number: String?,
    val app: String?,
    val direction: WaitDirection?,
    val startedAtMs: Long,
    val durationMs: Long,
    val decideAtMs: Long?,
) {
    val hasContact: Boolean get() = who != null
}

/** What the user has typed and picked. */
internal data class WaitView(val query: String = "", val filter: WaitFilter = WaitFilter.ALL, val sort: WaitSort = WaitSort.NEWEST)

/**
 * The rows on screen for a [WaitView]. Pure. A name matches in any case and any part; a number matches as the library search does
 * ([NumberSearch]: national and international forms, any script's digits, dialler punctuation ignored). A filter only: an extra row
 * is harmless, a missing one is not, so the number rule is the library's looser one, never [com.baba.callvault.utils.NumberMatch].
 */
internal object WaitlistQuery {

    fun shown(calls: List<WaitCall>, view: WaitView, numbers: NumberSearch.Context): List<WaitCall> {
        val typed = view.query.trim()
        val variants = NumberSearch.variants(typed, numbers)
        return calls.filter { passesFilter(it, view.filter) && matches(it, typed, variants) }.sortedWith(comparator(view.sort))
    }

    private fun passesFilter(call: WaitCall, filter: WaitFilter): Boolean = when (filter) {
        WaitFilter.ALL -> true
        WaitFilter.INCOMING -> call.direction == WaitDirection.INCOMING
        WaitFilter.OUTGOING -> call.direction == WaitDirection.OUTGOING
        WaitFilter.NO_CONTACT -> !call.hasContact
    }

    private fun matches(call: WaitCall, typed: String, variants: NumberSearch.Variants): Boolean {
        if (typed.isEmpty()) return true
        if (listOfNotNull(call.who, call.app, call.number).any { it.contains(typed, ignoreCase = true) }) return true
        val number = call.number ?: return false
        return !variants.isEmpty && NumberSearch.matches(PhoneNumberManager.asciiDigits(number), variants)
    }

    /** Ties break on the file name, so the order never jumps between two reads of the same rows. */
    private fun comparator(sort: WaitSort): Comparator<WaitCall> = when (sort) {
        WaitSort.NEWEST -> compareByDescending<WaitCall> { it.startedAtMs }
        WaitSort.OLDEST -> compareBy { it.startedAtMs }
        WaitSort.LONGEST -> compareByDescending { it.durationMs }
        WaitSort.SHORTEST -> compareBy { it.durationMs }
    }.thenBy { it.name }
}

/** What a bulk button acts on, and how its label must say it. */
internal enum class BulkScope { SELECTED, SHOWN, ALL }

internal data class BulkTarget(val names: List<String>, val scope: BulkScope)

/**
 * The selection rules. Rows already marked Deleted (waiting out their Undo) are never selected and never in a bulk action, and a row
 * a filter or a search hides is never acted on: a selected row that is hidden now is left alone, and the label says "all" only when
 * nothing is hidden.
 */
internal object WaitlistBulk {

    fun target(shown: List<WaitCall>, selected: Set<String>, marked: Set<String>, undecidedTotal: Int): BulkTarget {
        val open = shown.map { it.name }.filter { it !in marked }
        val picked = open.filter { it in selected }
        if (picked.isNotEmpty()) return BulkTarget(picked, BulkScope.SELECTED)
        val scope = if (open.isNotEmpty() && open.size == undecidedTotal) BulkScope.ALL else BulkScope.SHOWN
        return BulkTarget(open, scope)
    }

    fun hasShownSelection(shown: List<WaitCall>, selected: Set<String>, marked: Set<String>): Boolean =
        shown.any { it.name in selected && it.name !in marked }

    /** "Select all shown" when nothing shown is selected, else "Clear selection" (all of it, hidden rows included). */
    fun toggleAll(shown: List<WaitCall>, selected: Set<String>, marked: Set<String>): Set<String> =
        if (hasShownSelection(shown, selected, marked)) emptySet() else shown.map { it.name }.filterTo(LinkedHashSet()) { it !in marked }
}
