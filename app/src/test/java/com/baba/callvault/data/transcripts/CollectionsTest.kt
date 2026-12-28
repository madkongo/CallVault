/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #690: the collection cards and tabs are worked out from the UNFILTERED page sources (D4, D9, D10), and the Starred name is refused (D6). */
class CollectionsTest {

    private val label = "Starred"

    @Test fun `a tag on only hidden names has no card, and a card counts every distinct call its tabs show`() {
        // "gone" is trashed, merged away or vanished: no page shows it.
        val assignments = mapOf("a" to setOf("Work"), "b" to setOf("Work"), "gone" to setOf("Old"))
        val sources = Collections.Sources(recordings = setOf("a"), transcripts = setOf("a", "b"), summaries = setOf("b"))

        val cards = Collections.cards(assignments, emptySet(), sources, label)

        assertEquals(listOf(null, "Work"), cards.map { it.tag })
        val work = cards[1]
        assertEquals(1, work.recordings)
        assertEquals(2, work.transcripts)
        assertEquals(1, work.summaries)
        assertEquals("a and b, each once", 2, work.calls)
    }

    @Test fun `Starred comes first even when empty, and a tag spelled starred is a normal card that asks for a rename`() {
        val sources = Collections.Sources(setOf("a"), emptySet(), emptySet())

        val cards = Collections.cards(mapOf("a" to setOf("starred", "Zed", "alpha")), emptySet(), sources, label)

        assertTrue(cards[0].isStarred)
        assertEquals(0, cards[0].calls)
        assertEquals(listOf(null, "alpha", "starred", "Zed"), cards.map { it.tag })
        assertTrue("the old tag that is Starred's name is flagged", cards.first { it.tag == "starred" }.nameClashesStarred)
    }

    @Test fun `a collection tab keeps its failed and waiting members`() {
        val failed = TranscriptEntry("f", TranscriptState.FAILED)
        val done = TranscriptEntry("d", TranscriptState.DONE)
        val other = TranscriptEntry("x", TranscriptState.DONE)
        val page = TranscriptsPage.Groups(working = emptyList(), failed = listOf(failed), ready = listOf(done, other), waiting = listOf("w", "y"))

        val tab = page.narrowedTo(setOf("f", "d", "w"))

        assertEquals(listOf("f"), tab.failed.map { it.displayName })
        assertEquals(listOf("d"), tab.ready.map { it.displayName })
        assertEquals(listOf("w"), tab.waiting)
        assertEquals(setOf("f", "d", "w"), tab.shownNames())
    }

    @Test fun `a summaries tab keeps its failed members and Select all picks only the tab's ready rows`() {
        val page = SummariesPage.Groups(working = listOf(SummariesPage.Working("q", 10)), failed = listOf("f", "g"), ready = listOf("r", "s"))

        val tab = page.narrowedTo(setOf("q", "f", "r"))

        assertEquals(listOf("f"), tab.failed)
        assertEquals(setOf("r"), tab.selectableNames())
        assertEquals(setOf("q", "f", "r"), tab.shownNames())
    }

    @Test fun `the Starred name is refused for a new collection and for a rename, with Turkish dotted I folding`() {
        assertEquals(Collections.NameVerdict.STARRED, Collections.verdict("starred", emptyList(), null, label))
        assertEquals(Collections.NameVerdict.STARRED, Collections.verdict(" STARRED ", listOf("Work"), "Work", label))
        // The localized label is refused too, whatever its case.
        assertEquals(Collections.NameVerdict.STARRED, Collections.verdict("yıldızlı", emptyList(), null, "Yıldızlı"))
        assertEquals(Collections.NameVerdict.OK, Collections.verdict("Work", emptyList(), null, label))
    }

    @Test fun `a rename onto another collection merges, onto itself is unchanged, and a case variant keeps the existing spelling`() {
        assertEquals(Collections.NameVerdict.MERGES, Collections.verdict("family", listOf("Work", "Family"), "Work", label))
        assertEquals(Collections.NameVerdict.UNCHANGED, Collections.verdict("Work", listOf("Work"), "Work", label))
        assertEquals(Collections.NameVerdict.EMPTY, Collections.verdict("   ", emptyList(), null, label))
        assertEquals("Family", TagName.canonical("family", listOf("Family")))
        assertNull(TagName.canonical("  "))
    }

    @Test fun `the Add sheet leaves out a tag named Starred and lists the rest by name`() {
        assertEquals(listOf("alpha", "Zed"), Collections.sheetTags(listOf("Zed", "starred", "alpha", "Favoris"), "Favoris"))
    }
}
