/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.net.Uri
import com.baba.callvault.data.calls.CallKind
import com.baba.callvault.data.calls.PhoneCall
import com.baba.callvault.data.recordings.CallOrigin
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.search.NumberSearch
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.safelog.SafeLine
import com.google.i18n.phonenumbers.PhoneNumberUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G11 design note §3.1, §3.3, §3.4 (N2-126, N2-107, N2-141, #428 part 4): the listing build, through its real entry point. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeListingTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    @Before
    fun fresh() = HomeListing.resetForTest()

    private val il = HomeRegion("IL", HomeRegion.Source.SIM)
    private val none = HomeRegion(null, HomeRegion.Source.NONE)
    private val phoneName = "20260101_100000.000+0200_in_0501234567.ogg"
    private val appName = "20260101_110000.000+0200_voip-WhatsApp_Dana.ogg"
    private val telegramName = "20260101_120000.000+0200_voip-Telegram_Lee.ogg"
    private val importName = "20260101_130000.000+0200_import_Voice.m4a"
    private val library = listOf(
        item(phoneName, number = "+972501234567", startedAt = 1_000_000L),
        item(appName, voipApp = "WhatsApp", contactName = "Dana", startedAt = 2_000_000L),
        item(telegramName, voipApp = "Telegram", contactName = "Lee", startedAt = 3_000_000L),
        item(importName, isImported = true),
    )

    // --- M1: loading is not empty ---------------------------------------------------------------------------------------------
    @Test fun `before the first read the listing is LOADING and says nothing`() {
        val built = listingOf(HomeViewModel.HomeUiState(hasLoaded = false))

        assertEquals(HomeListing.Basis.NotLoaded, built.basis)
        assertEquals(HomeListing.Basis.NotLoaded, HomeListing.LOADING.basis)
    }

    @Test fun `an empty library that is still being seeded is FINDING, not none`() {
        val state = HomeViewModel.HomeUiState(hasLoaded = true)

        assertEquals(RecordingsEmptyState.FINDING, listingOf(state, seeding = true).emptyState)
        assertEquals(RecordingsEmptyState.LIBRARY_EMPTY, listingOf(state, seeding = false).emptyState)
    }

    // --- M2: cancellation, immutability, call history only when shown -----------------------------------------------------------
    @Test fun `a superseded build stops within one chunk of rows`() = runBlocking {
        val many = (1..5_000).map { item("20260101_10%04d.000+0200_in_050123%04d.ogg".format(it, it), number = "050123$it") }
        val state = HomeViewModel.HomeUiState(recordings = many, hasLoaded = true)
        var chunks = 0
        lateinit var job: Job
        job = launch(Dispatchers.Default) {
            HomeListing.build(
                ListingInputs.of(state, false, none), RecordingKeys.build(many), NumberSearch.contextFor(null, none),
                onChunk = { chunks++; if (chunks == 2) job.cancel() },
            )
        }
        job.join()

        assertTrue("cancelled", job.isCancelled)
        assertTrue("stopped within a chunk or two of the cancel, not after all passes: $chunks", chunks <= 4)
    }

    @Test fun `the published keys are swapped whole and never mutated`() = runBlocking {
        val cache = RecordingKeysCache()
        val first = cache.keysFor(library)
        val firstRows = first.rows.toList()
        val same = cache.keysFor(library)
        val other = cache.keysFor(library.take(2))

        assertSame(first, same)
        assertEquals(2, other.rows.size)
        assertEquals(firstRows, first.rows)
        assertEquals(4, first.rows.size)
    }

    @Test fun `no call history is built unless the calls view is on`() {
        val calls = listOf(PhoneCall(1_000_000L, 30, CallKind.INCOMING, number = "+972501234567"))
        val base = HomeViewModel.HomeUiState(recordings = library, hasLoaded = true, phoneCalls = calls)

        assertNull(listingOf(base).callHistory)
        assertNotNull(listingOf(base.copy(callsView = true)).callHistory)
    }

    // --- invalid filters are reported, never from an unsettled listing -----------------------------------------------------------
    @Test fun `a date or app that is gone is reported only by a loaded, settled listing`() {
        val state = HomeViewModel.HomeUiState(recordings = library, hasLoaded = true, dateFilter = "Jan 1, 1999", appFilter = "app:signal")

        val settled = listingOf(state)
        assertEquals("Jan 1, 1999", settled.invalidDateFilter)
        assertEquals("app:signal", settled.invalidAppFilter)
        val seeding = listingOf(state, seeding = true)
        assertNull(seeding.invalidDateFilter)
        assertNull(seeding.invalidAppFilter)
        val unloaded = listingOf(state.copy(hasLoaded = false))
        assertNull(unloaded.invalidDateFilter)
        assertNull(unloaded.invalidAppFilter)
    }

    @Test fun `a date and an app that exist are not reported`() {
        val day = com.baba.callvault.data.recordings.RecordingsRepository.dayKey(library[0])
        val state = HomeViewModel.HomeUiState(recordings = library, hasLoaded = true, dateFilter = day, appFilter = "app:whatsapp")

        assertNull(listingOf(state).invalidDateFilter)
        assertNull(listingOf(state).invalidAppFilter)
    }

    // --- N2-107: a number finds its call in either form --------------------------------------------------------------------------
    @Test fun `a national number finds the call stored in international form, and the reverse`() {
        val intl = HomeViewModel.HomeUiState(recordings = library, hasLoaded = true, contactQuery = "0501234567")
        val national = HomeViewModel.HomeUiState(
            recordings = listOf(item(phoneName, number = "0501234567")), hasLoaded = true, contactQuery = "+972501234567",
        )

        assertEquals(listOf(phoneName), listingOf(intl, region = il).rows.map { it.displayName })
        assertEquals(listOf(phoneName), listingOf(national, region = il).rows.map { it.displayName })
    }

    @Test fun `with no region a leading 0 is read as the trunk prefix and the line says so once, with no number in it`() {
        val state = HomeViewModel.HomeUiState(recordings = library, hasLoaded = true, contactQuery = "0501234567")
        val lines = ArrayList<SafeLine>()
        runBlocking {
            repeat(2) {
                HomeListing.build(ListingInputs.of(state, false, none), RecordingKeys.build(library), NumberSearch.contextFor(PhoneNumberUtil.getInstance(), none), note = { lines += it })
            }
        }

        assertEquals(1, lines.size)
        assertFalse(lines.single().render().contains("050"))
        assertEquals(listOf(phoneName), listingOf(state, region = none).rows.map { it.displayName })
    }

    @Test fun `the all-calls rows are found by a number in either form`() {
        val calls = listOf(PhoneCall(9_000_000L, 30, CallKind.MISSED, number = "+972521111111"))
        val state = HomeViewModel.HomeUiState(recordings = library, hasLoaded = true, phoneCalls = calls, callsView = true, contactQuery = "0521111111")

        val entries = listingOf(state, region = il).callHistory!!

        assertEquals(1, entries.size)
        assertTrue(entries.single() is com.baba.callvault.data.calls.CallHistory.Entry.NotRecorded)
    }

    // --- N2-141, #428 part 4: one origin for the label, the chips and the filter -------------------------------------------------
    @Test fun `the chips list each origin present with its count`() {
        val state = HomeViewModel.HomeUiState(recordings = library + item("20260101_140000.000+0200_voip-whatsapp_Eve.ogg", voipApp = "whatsapp"), hasLoaded = true)

        val options = listingOf(state).appFilters

        assertEquals(mapOf("app:whatsapp" to 2, "phone" to 1, "app:telegram" to 1, "imported" to 1), options.associate { it.key to it.count })
        assertEquals("app:whatsapp", options.first().key)
    }

    @Test fun `the app filter is one more AND facet`() {
        fun names(filter: String?, query: String = "") = listingOf(
            HomeViewModel.HomeUiState(recordings = library, hasLoaded = true, appFilter = filter, contactQuery = query),
        ).rows.map { it.displayName }

        assertEquals(listOf(phoneName), names("phone"))
        assertEquals(listOf(appName), names("app:whatsapp"))
        assertEquals(listOf(importName), names("imported"))
        assertEquals(emptyList<String>(), names("app:whatsapp", query = "lee"))
        assertEquals(library.map { it.displayName }, names(null))
    }

    @Test fun `an app filter that leaves nothing is the filter card, not the library card`() {
        val state = HomeViewModel.HomeUiState(recordings = library, hasLoaded = true, appFilter = "other")

        assertEquals(RecordingsEmptyState.NO_FILTER_MATCH, listingOf(state).emptyState)
        assertTrue(state.hasActiveFilters)
        assertFalse(state.copy(appFilter = null).hasActiveFilters)
    }

    @Test fun `in all calls an app origin shows recorded entries of it and Phone shows phone calls recorded or not`() {
        val calls = listOf(
            PhoneCall(1_000_000L, 30, CallKind.INCOMING, number = "+972501234567"),
            PhoneCall(5_000_000L, 0, CallKind.MISSED, number = "+972529999999"),
        )
        fun entries(filter: String?) = listingOf(
            HomeViewModel.HomeUiState(recordings = library, hasLoaded = true, phoneCalls = calls, callsView = true, appFilter = filter),
        ).callHistory!!

        assertEquals(2, entries("phone").size)
        assertEquals(1, entries("app:whatsapp").size)
        assertTrue(entries("app:whatsapp").single() is com.baba.callvault.data.calls.CallHistory.Entry.Recorded<*>)
        assertEquals(1, entries("imported").size)
        assertEquals(calls.size + library.size - 1, entries(null).size)
    }

    private fun item(
        name: String,
        number: String? = null,
        voipApp: String? = null,
        contactName: String? = null,
        startedAt: Long? = null,
        isImported: Boolean = false,
    ) = RecordingItem(
        uri = Uri.parse("content://test/$name"),
        displayName = name,
        sizeBytes = 1_000L,
        lastModified = 0L,
        direction = null,
        displayDate = null,
        startedAtMillis = startedAt,
        number = number,
        contactName = contactName,
        voipApp = voipApp,
        isImported = isImported,
    )
}
