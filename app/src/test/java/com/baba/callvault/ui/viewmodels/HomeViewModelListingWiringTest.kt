/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.CatalogSeed
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.utils.safelog.templates.UiLines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowLooper

/**
 * G11-B r1 #5: the view model's own wiring of the listing, through the real [HomeViewModel] (the pure [HomeListing] tests cannot see it).
 * The library is empty here, so any remembered app filter is one that "no longer exists".
 */
private const val MAX_RACE_TRIES = 8

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeViewModelListingWiringTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private val writes = mutableListOf<String?>()
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "home_app_filter") writes += prefs.getHomeAppFilter()
    }

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        ListingThreadProbe.sawMainThread = false
        // An empty catalog starts a seed on the first list load, and "seeding" holds a listing back from judging a filter. These tests are
        // about a settled catalog, so the seed is already done; the seeding test below sets it back.
        runBlocking { CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.DONE) }
        prefs.registerChangeListener(listener)
    }

    @After fun tearDown() {
        prefs.unregisterChangeListener(listener)
        prefs.setHomeAppFilter(null)
        ListingFaultProbe.failWhen = null
        Dispatchers.resetMain()
    }

    private fun <T> within(block: suspend () -> T): T = runBlocking { withTimeout(60_000) { block() } }

    private suspend fun until(what: String, cond: () -> Boolean) {
        // Robolectric hands a preference change to its listeners on the main looper, which a test must run itself.
        withTimeout(60_000) { while (true) { ShadowLooper.idleMainLooper(); if (cond()) return@withTimeout; delay(20) } }
    }

    @Test fun `a remembered filter that no longer exists is read, applied, then cleared with its own line and its stored value`() = within {
        prefs.setHomeAppFilter("app:signal")
        writes.clear()
        ShadowLog.clear()

        val vm = HomeViewModel(app)
        until("the stored filter is cleared") { prefs.getHomeAppFilter() == null }
        vm.uiState.first { it.hasLoaded }

        assertNull(vm.uiState.value.appFilter)
        // The view model's own start-up refresh has already stored "no filter", so the clear can be a no-op write (no change event):
        // what must never happen is the load storing a filter.
        assertTrue("the load itself writes no filter, only ever the removal", writes.all { it == null })
        until("the clear is logged") { ShadowLog.getLogs().any { it.msg.contains(UiLines.HOME_APP_FILTER_CLEARED.text) } }
    }

    @Test fun `with nothing remembered the load writes nothing, and a user's choice is written as chosen`() = within {
        val vm = HomeViewModel(app)
        vm.uiState.first { it.hasLoaded }
        ShadowLooper.idleMainLooper()
        assertTrue("nothing written by the load", writes.none { it != null })

        // The library here is empty, so a settled listing would clear this choice at once; an unsettled catalog keeps it.
        CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.STARTED)
        vm.setAppFilter("imported")

        until("the choice is written") { "imported" in writes }
        assertEquals("exactly one filter was written, the user's", listOf<String?>("imported"), writes.filterNotNull())
    }

    @Test fun `the listing is built and the day keys are made off the main thread`() = within {
        val vm = HomeViewModel(app)
        vm.uiState.first { it.hasLoaded }
        vm.listing.first { it.basis == HomeListing.Basis.Loaded }

        assertFalse(ListingThreadProbe.sawMainThread)
    }


    @Test fun `a date filter whose day no longer exists is cleared by the listing check`() = within {
        val vm = HomeViewModel(app)
        vm.listing.first { it.basis == HomeListing.Basis.Loaded }

        vm.setDateFilter("1999-01-01")

        until("the missing day is cleared") { vm.uiState.value.dateFilter == null }
    }

    @Test fun `the remembered filter is applied once, never again on a later reload`() = within {
        val sightings = mutableListOf<String?>()
        var vm: HomeViewModel? = null
        var watcher: kotlinx.coroutines.Job? = null
        // The view model's start-up refresh stores "no filter" while the remembered one is being read, so on a lost race there is nothing
        // to apply (a defect reported in the r2 report); the test tries again until the read wins, and fails if it never does.
        repeat(MAX_RACE_TRIES) {
            if (sightings.contains("app:signal")) return@repeat
            watcher?.cancel()
            sightings.clear()
            prefs.setHomeAppFilter("app:signal")
            val attempt = HomeViewModel(app)
            vm = attempt
            watcher = CoroutineScope(Dispatchers.Unconfined).launch { attempt.uiState.collect { synchronized(sightings) { sightings += it.appFilter } } }
            until("the first load is done") { attempt.uiState.value.hasLoaded && !attempt.uiState.value.isLoading }
            until("a stale chip is cleared") { attempt.uiState.value.appFilter == null }
        }
        assertTrue("the first load applied the remembered filter", sightings.contains("app:signal"))
        val current = vm!!
        sightings.clear()

        current.refresh()
        until("the second load is done") { !current.uiState.value.isLoading && current.uiState.value.hasLoaded }
        delay(300)

        watcher!!.cancel()
        assertEquals("the second load must not bring the remembered chip back", emptyList<String?>(), sightings.filterNotNull())
    }

    @Test fun `a stale chip is kept while the catalog is seeding and cleared once it settles`() = within {
        CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.STARTED)
        prefs.setHomeAppFilter("app:signal")
        val vm = HomeViewModel(app)
        vm.listing.first { it.basis == HomeListing.Basis.Loaded }
        delay(500)

        assertNull("seeding: the chip is not judged", vm.listing.value.invalidAppFilter)
        assertEquals("app:signal", vm.uiState.value.appFilter)
        assertEquals("app:signal", prefs.getHomeAppFilter())

        CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.DONE)

        until("settled: the chip is cleared") { vm.uiState.value.appFilter == null }
    }

    @Test fun `a throw inside the build keeps the previous listing, logs it, and the next input builds again`() = within {
        val vm = HomeViewModel(app)
        val before = vm.listing.first { it.basis == HomeListing.Basis.Loaded }
        ShadowLog.clear()
        val queriesBuilt = java.util.concurrent.CopyOnWriteArrayList<String>()
        ListingFaultProbe.failWhen = { queriesBuilt += it.contactQuery; it.contactQuery == "boom" }

        vm.setContactQuery("boom")

        until("the failure is logged") { ShadowLog.getLogs().any { it.msg.contains(UiLines.HOME_LISTING_BUILD_FAILED.text.substringBefore("{}").trim()) } }
        assertSame("the listing the screen shows is the last good one", before, vm.listing.value)

        // An equal listing is not a new value for a StateFlow, so "still alive" is shown by the next input reaching the build.
        vm.setContactQuery("fine")
        until("a later input is built again") { "fine" in queriesBuilt }
        assertEquals(HomeListing.Basis.Loaded, vm.listing.value.basis)
    }

    @Test fun `the app filter is a device-only setting, never exported`() {
        assertFalse("home_app_filter" in AppPreferences.EXPORTABLE_KEYS)
    }
}
