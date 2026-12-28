/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.SummariesPage
import com.baba.callvault.data.transcripts.TranscriptsPage
import com.baba.callvault.ui.navigation.AppScreen
import com.baba.callvault.ui.navigation.HomeSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/**
 * #690 D11, D12, D26: the Collections section's shell state. The selection is cleared in every click that enters, switches or
 * leaves; leaving drops a pending name and says so; a bulk text delete belongs to a page only when its section is that page.
 * Tested on the state the screen uses, not through Compose.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CollectionShellTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun `Collections is a section of its own, opened from its stored key, with every setting in its scope`() {
        assertEquals(HomeSection.Collections, HomeSection.opening(AppScreen.Home, "collections"))
        assertEquals(SettingsScope.ALL, SettingsGroups.scopeFor(HomeSection.Collections))
    }

    @Test fun `a bulk text delete goes to the page of its own section only, never Transcripts by default`() {
        assertEquals(LibraryRowActions.Page.Summaries, libraryDeletePageOf(HomeSection.Summaries))
        assertEquals(LibraryRowActions.Page.Transcripts, libraryDeletePageOf(HomeSection.Transcripts))
        assertNull(libraryDeletePageOf(HomeSection.Collections))
        assertNull(libraryDeletePageOf(null))
    }

    @Test fun `opening a collection and switching tabs clear the selection in the same click`() {
        val state = collectionShellStateForTest()
        var cleared = 0

        state.open("Work") { cleared++ }
        state.selectTab(CollectionTab.SUMMARIES) { cleared++ }
        state.selectTab(CollectionTab.SUMMARIES) { cleared++ } // the same tab: nothing to clear

        assertEquals(2, cleared)
        assertEquals("Work", state.openTag)
        assertEquals(CollectionTab.SUMMARIES, state.tab)
    }

    @Test fun `leaving a collection clears both selections and the pending name, and says the name was not made`() {
        val state = collectionShellStateForTest()
        var cleared = 0
        state.open(null) { }
        assertTrue("Starred is open", state.isOpen && state.openStarred)
        state.pendingName = "Family"

        state.leave(context) { cleared++ }

        assertEquals(1, cleared)
        assertFalse(state.isOpen)
        assertNull(state.pendingName)
        assertEquals(context.getString(R.string.collection_not_made, "Family"), ShadowToast.getTextOfLatestToast())
    }

    private fun item(name: String) = RecordingItem(
        uri = Uri.parse("content://test/$name"), displayName = name, sizeBytes = 1L, lastModified = 0L,
        direction = null, displayDate = null, startedAtMillis = null, number = null,
    )

    private val noTranscripts = TranscriptsPage.Groups(emptyList(), emptyList(), emptyList(), emptyList())
    private val noSummaries = SummariesPage.Groups(emptyList(), emptyList(), emptyList())

    @Test fun `an open collection draws a spinner, never its empty text, until every source has answered`() {
        val tags = mapOf("a" to setOf("Work"))
        val rows = listOf(item("a"), item("b"))
        // Back from a call: every source starts again from null, one answering at a time.
        val partial = listOf(
            CollectionSources(null, emptySet(), rows, noTranscripts, noSummaries),
            CollectionSources(tags, null, rows, noTranscripts, noSummaries),
            CollectionSources(tags, emptySet(), null, noTranscripts, noSummaries),
            CollectionSources(tags, emptySet(), rows, null, noSummaries),
            CollectionSources(tags, emptySet(), rows, noTranscripts, null),
        )
        partial.forEachIndexed { i, sources -> assertNull("source $i still loading: the tab shows a spinner", sources.open("Work")) }

        val open = CollectionSources(tags, emptySet(), rows, noTranscripts, noSummaries).open("Work")

        assertNotNull(open)
        assertEquals(listOf("a"), open!!.recordings.map { it.displayName })
        assertEquals(1, open.card.calls)
    }

    @Test fun `a slow add opens the new collection only while the user is still in Collections, and clears no selection`() {
        val stayed = collectionShellStateForTest()
        val visit = stayed.visitId

        stayed.openAfterAdd(visit, "Work")

        assertEquals("still on the grid: the new collection opens", "Work", stayed.openTag)

        val left = collectionShellStateForTest()
        var cleared = 0
        val before = left.visitId
        left.leave(context) { cleared++ } // went to Recordings while the add was saving
        val clearedByLeave = cleared

        left.openAfterAdd(before, "Work")

        assertFalse("the user left: nothing opens behind them", left.isOpen)
        assertEquals("the late add clears no selection", clearedByLeave, cleared)
    }

    @Test fun `leaving Collections from its grid for another section ends the visit, so a late add opens nothing`() {
        val state = collectionShellStateForTest()
        var cleared = 0
        val visit = state.visitId // Add pressed on the pick; the grid shows while the add saves

        state.sectionChanged(inCollections = false, context = context) { cleared++ } // the user goes to Recordings
        state.openAfterAdd(visit, "Work")

        assertFalse("nothing opens behind the user", state.isOpen)
        assertEquals("nothing was open, so no selection is cleared", 0, cleared)
    }
}
