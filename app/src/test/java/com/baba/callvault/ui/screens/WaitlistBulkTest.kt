/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import com.baba.callvault.services.recording.aftercall.AfterCallEngagement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What Keep and Delete act on: the selected rows that are on screen, else every row on screen. A row a filter or a search hides is
 * never acted on unless the label says "all", which it says only when nothing is hidden.
 */
class WaitlistBulkTest {

    private fun call(name: String) = WaitCall(name, who = null, number = null, app = null, direction = null, startedAtMs = 0, durationMs = 0, decideAtMs = null)

    private val a = call("a.ogg")
    private val b = call("b.ogg")
    private val c = call("c.ogg")

    @Test
    fun `no selection and nothing hidden acts on all`() {
        val t = WaitlistBulk.target(shown = listOf(a, b, c), selected = emptySet(), marked = emptySet(), undecidedTotal = 3)
        assertEquals(BulkTarget(listOf("a.ogg", "b.ogg", "c.ogg"), BulkScope.ALL), t)
    }

    @Test
    fun `no selection with rows hidden by a filter acts on the shown rows only, and says so`() {
        val t = WaitlistBulk.target(shown = listOf(a, c), selected = emptySet(), marked = emptySet(), undecidedTotal = 3)
        assertEquals(BulkTarget(listOf("a.ogg", "c.ogg"), BulkScope.SHOWN), t)
    }

    @Test
    fun `a selection acts on the selected rows only`() {
        val t = WaitlistBulk.target(shown = listOf(a, b, c), selected = setOf("b.ogg"), marked = emptySet(), undecidedTotal = 3)
        assertEquals(BulkTarget(listOf("b.ogg"), BulkScope.SELECTED), t)
    }

    @Test
    fun `a selected row a filter now hides is not acted on`() {
        val t = WaitlistBulk.target(shown = listOf(a, c), selected = setOf("b.ogg", "c.ogg"), marked = emptySet(), undecidedTotal = 3)
        assertEquals(BulkTarget(listOf("c.ogg"), BulkScope.SELECTED), t)
    }

    @Test
    fun `a selection a filter hides entirely never turns the buttons onto the shown rows`() {
        val hiddenOnly = WaitlistBulk.target(shown = listOf(a, c), selected = setOf("b.ogg"), marked = emptySet(), undecidedTotal = 3)
        assertEquals("still the selection, nothing of it shown: the buttons act on nothing", BulkTarget(emptyList(), BulkScope.SELECTED), hiddenOnly)
    }

    private val starred = call("s.ogg").copy(kept = AfterCallEngagement.Kind.STARRED)
    private val noted = call("n.ogg").copy(kept = AfterCallEngagement.Kind.NOTED)

    @Test
    fun `Delete on the shown rows leaves starred, tagged and noted calls out, and counts them`() {
        val shown = listOf(a, starred, b, noted)
        val keep = WaitlistBulk.target(shown, selected = emptySet(), marked = emptySet(), undecidedTotal = 4)
        assertEquals("Keep takes them all", BulkTarget(listOf("a.ogg", "s.ogg", "b.ogg", "n.ogg"), BulkScope.ALL), keep)
        assertEquals(
            "not 'all' any more: two are left out",
            BulkTarget(listOf("a.ogg", "b.ogg"), BulkScope.SHOWN, spared = 2),
            WaitlistBulk.deleteTarget(keep, shown),
        )
    }

    @Test
    fun `a starred call the user selected is deleted when they say so`() {
        val shown = listOf(a, starred)
        val keep = WaitlistBulk.target(shown, selected = setOf("s.ogg"), marked = emptySet(), undecidedTotal = 2)
        assertEquals(BulkTarget(listOf("s.ogg"), BulkScope.SELECTED), WaitlistBulk.deleteTarget(keep, shown))
    }

    @Test
    fun `a row already marked Deleted is never in a bulk action`() {
        val t = WaitlistBulk.target(shown = listOf(a, b, c), selected = setOf("a.ogg", "b.ogg"), marked = setOf("b.ogg"), undecidedTotal = 2)
        assertEquals(BulkTarget(listOf("a.ogg"), BulkScope.SELECTED), t)
        val all = WaitlistBulk.target(shown = listOf(a, b, c), selected = emptySet(), marked = setOf("b.ogg"), undecidedTotal = 2)
        assertEquals(BulkTarget(listOf("a.ogg", "c.ogg"), BulkScope.ALL), all)
    }

    @Test
    fun `nothing shown is an empty target`() {
        val t = WaitlistBulk.target(shown = emptyList(), selected = emptySet(), marked = emptySet(), undecidedTotal = 3)
        assertTrue(t.names.isEmpty())
        assertEquals(BulkScope.SHOWN, t.scope)
    }

    @Test
    fun `select all shown, then clear selection`() {
        val selectedAll = WaitlistBulk.toggleAll(shown = listOf(a, b), selected = emptySet(), marked = setOf("b.ogg"))
        assertEquals("a marked row is not selected", setOf("a.ogg"), selectedAll)
        assertEquals(emptySet<String>(), WaitlistBulk.toggleAll(shown = listOf(a, b), selected = selectedAll, marked = emptySet()))
        assertTrue(WaitlistBulk.hasSelection(setOf("a.ogg"), emptySet()))
    }

    @Test
    fun `with only hidden rows selected the toggle clears the selection, the one way to reach the shown rows`() {
        assertEquals(emptySet<String>(), WaitlistBulk.toggleAll(shown = listOf(a, c), selected = setOf("b.ogg"), marked = emptySet()))
    }

    @Test
    fun `what the user typed, picked, selected and marked survives a rotation`() {
        val ui = WaitlistUi(
            view = WaitView(query = "05|0", filter = WaitFilter.NO_CONTACT, sort = WaitSort.LONGEST),
            selected = setOf("a.ogg"),
            marks = WaitingListModel().delete("b.ogg", 5).deleteAll(listOf("d.ogg", "e.ogg"), 7),
            confirm = BulkTarget(listOf("c.ogg", "a.ogg"), BulkScope.SHOWN, spared = 3),
        )
        assertEquals(ui, WaitlistUi.decode(ui.encode()))
        assertEquals("junk reads as the defaults", WaitlistUi(), WaitlistUi.decode(listOf("zz|1", "f|NOPE", "k|NOPE", "c|x.ogg")))
    }
}
