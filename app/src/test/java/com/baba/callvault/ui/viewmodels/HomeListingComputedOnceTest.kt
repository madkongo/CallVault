/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.net.Uri
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.utils.HomeRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review C166, now through [HomeListing] (G11-B, N2-126): the listing used to be lazy getters on the state, computed on whichever thread
 * read them. It is one immutable value built off the main thread, once per change of [ListingInputs]. Two states that differ only in
 * what the list does not read (the deleting spinner, the status card) give EQUAL inputs, so `distinctUntilChanged` does not rebuild;
 * a changed query gives a new listing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeListingComputedOnceTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val none = HomeRegion(null, HomeRegion.Source.NONE)
    private val recordings = (1..5).map { item("$it.m4a", "Dana $it") }

    @Test
    fun `states that differ only in what the list does not read give equal inputs`() {
        val state = HomeViewModel.HomeUiState(recordings = recordings, contactQuery = "dana")
        val spinning = state.copy(deletingUris = setOf(Uri.parse("content://test/1.m4a")), status = HomeViewModel.HomeStatus.NO_FOLDER)

        assertEquals(ListingInputs.of(state, false, none), ListingInputs.of(spinning, false, none))
    }

    @Test
    fun `a changed query is new inputs and ranks again`() {
        val state = HomeViewModel.HomeUiState(recordings = recordings, contactQuery = "dana 1")
        val typedMore = state.copy(contactQuery = "dana 2")

        assertNotEquals(ListingInputs.of(state, false, none), ListingInputs.of(typedMore, false, none))
        assertEquals(listOf("1.m4a"), listingOf(state).rows.map { it.displayName })
        assertEquals(listOf("2.m4a"), listingOf(typedMore).rows.map { it.displayName })
        assertEquals(setOf("2.m4a"), listingOf(typedMore).reasons.keys)
    }

    @Test
    fun `the same inputs build an equal listing`() {
        val state = HomeViewModel.HomeUiState(recordings = recordings, contactQuery = "dana")

        assertEquals(listingOf(state), listingOf(state))
    }

    private fun item(name: String, contactName: String) = RecordingItem(
        uri = Uri.parse("content://test/$name"),
        displayName = name,
        sizeBytes = 1_000L,
        lastModified = 0L,
        direction = null,
        displayDate = null,
        startedAtMillis = null,
        number = null,
        contactName = contactName,
    )
}
