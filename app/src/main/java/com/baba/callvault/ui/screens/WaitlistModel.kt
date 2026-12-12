/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import com.baba.callvault.data.search.NumberSearch
import com.baba.callvault.services.recording.aftercall.AfterCallEngagement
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
 * [kept] says why the call counts as one the user engaged with (starred, tagged, noted ...), null when not: a Delete on the shown rows
 * leaves such a call out ([WaitlistBulk.deleteTarget]).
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
    val kept: AfterCallEngagement.Kind? = null,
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

/**
 * [spared]: engaged calls a Delete on the shown rows left out (they are kept); the confirmation says how many. [engaged]: engaged calls
 * the user ticked by hand that a SELECTED Delete includes; the confirmation names how many will be deleted (review r2 H1).
 */
internal data class BulkTarget(val names: List<String>, val scope: BulkScope, val spared: Int = 0, val engaged: Int = 0)

/**
 * The selection rules. Rows already marked Deleted (waiting out their Undo) are never selected and never in a bulk action, and a row
 * a filter or a search hides is never acted on.
 * - While anything is selected, the buttons act on the selected rows that are shown, and on nothing when a filter hides all of them
 *   (review r1 M2: they never switch to the shown rows behind the user's back). Clearing the selection is the way to the shown rows.
 * - With nothing selected they act on every shown row; the label says "all" only when nothing is hidden.
 * - A Delete on the shown rows leaves starred, marked, tagged, noted, transcribed and unreadable calls out (the timeout keeps those
 *   too), and "Select all shown" never selects them, so both bulk gestures delete the same rows (review r2 H1). A call ticked by
 *   hand is deleted, because the user picked it, but only after a confirmation that counts it ([needsConfirm]).
 */
internal object WaitlistBulk {

    fun target(shown: List<WaitCall>, selected: Set<String>, marked: Set<String>, undecidedTotal: Int): BulkTarget {
        val open = shown.map { it.name }.filter { it !in marked }
        if (hasSelection(selected, marked)) return BulkTarget(open.filter { it in selected }, BulkScope.SELECTED)
        val scope = if (open.isNotEmpty() && open.size == undecidedTotal) BulkScope.ALL else BulkScope.SHOWN
        return BulkTarget(open, scope)
    }

    /** What Delete acts on, from Keep's [keep] target: the same rows, less the engaged ones unless the user selected them (counted). */
    fun deleteTarget(keep: BulkTarget, shown: List<WaitCall>): BulkTarget {
        val engaged = shown.filter { it.kept != null }.mapTo(HashSet()) { it.name }
        if (keep.scope == BulkScope.SELECTED) return keep.copy(engaged = keep.names.count { it in engaged })
        val names = keep.names.filter { it !in engaged }
        val spared = keep.names.size - names.size
        return if (spared == 0) keep else BulkTarget(names, BulkScope.SHOWN, spared)
    }

    /** A single plain call is marked at once (its Undo is the confirmation); several, any left out, or any engaged one ask first. */
    fun needsConfirm(target: BulkTarget): Boolean = target.names.size > 1 || target.spared > 0 || target.engaged > 0

    /** Anything selected, shown or hidden (a marked row never counts). */
    fun hasSelection(selected: Set<String>, marked: Set<String>): Boolean = selected.any { it !in marked }

    /** "Clear selection" (all of it, hidden rows included) while anything is selected, else "Select all shown", engaged rows left out. */
    fun toggleAll(shown: List<WaitCall>, selected: Set<String>, marked: Set<String>): Set<String> =
        if (hasSelection(selected, marked)) {
            emptySet()
        } else {
            shown.filter { it.kept == null && it.name !in marked }.mapTo(LinkedHashSet()) { it.name }
        }
}
