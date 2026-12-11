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
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.utils.safelog.templates.UiLines
import com.baba.callvault.testing.ViewModelScopes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
 *
 * A remembered filter is applied and cleared again within milliseconds of the view model's construction, so a test that subscribes to
 * the state AFTER constructing it can miss the chip altogether (r3 finding: on a loaded machine the test thread is descheduled between
 * the two, which is what the old retry loop was hiding; nothing writes "no filter" before the remembered one is read). Tests therefore
 * prove "the remembered filter was applied" by what it leaves behind: its own clear line and the removed stored value.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeViewModelListingWiringTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    /** HomeViewModel's init watches the install job, so it needs a WorkManager; without one the watcher threw into the next test of the fork. */
    @get:Rule
    val workManager = IsolatedWorkManagerRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private val writes = mutableListOf<String?>()
    private val made = mutableListOf<HomeViewModel>()

    /** Every view model is stopped in [tearDown]: a leftover one would go on clearing or writing the shared preference under the next test. */
    private fun newVm(): HomeViewModel = HomeViewModel(app).also { made += it }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "home_app_filter") writes += prefs.getHomeAppFilter()
    }

    @Before fun setUp() {
        // Work is accepted but never run: an empty catalog's seed worker would otherwise finish the seeding the "seeding" test holds open.
        workManager.start(androidx.work.Configuration.Builder().setExecutor { }.build())
        Dispatchers.setMain(Dispatchers.Unconfined)
        ListingThreadProbe.sawMainThread = false
        // An empty catalog starts a seed on the first list load, and "seeding" holds a listing back from judging a filter. These tests are
        // about a settled catalog, so the seed is already done; the seeding test below sets it back.
        runBlocking { CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.DONE) }
        prefs.registerChangeListener(listener)
    }

    @After fun tearDown() {
        prefs.unregisterChangeListener(listener)
        ViewModelScopes.end(made) // joined, not just cancelled, before resetMain
        made.clear()
        prefs.setHomeAppFilter(null)
        ListingFaultProbe.failWhen = null
        Dispatchers.resetMain()
    }

    private fun <T> within(block: suspend () -> T): T = runBlocking { withTimeout(60_000) { block() } }

    private suspend fun until(what: String, cond: () -> Boolean) {
        // Robolectric hands a preference change to its listeners on the main looper, which a test must run itself.
        withTimeout(60_000) { while (true) { ShadowLooper.idleMainLooper(); if (cond()) return@withTimeout; delay(20) } }
    }

    private fun clearLines() = ShadowLog.getLogs().count { it.msg.contains(UiLines.HOME_APP_FILTER_CLEARED.text) }

    /** The stored filter, with its own change event already delivered, so a test counts only the writes the view model makes. */
    private fun remember(key: String) {
        prefs.setHomeAppFilter(key)
        ShadowLooper.idleMainLooper()
        writes.clear()
        ShadowLog.clear()
    }

    @Test fun `a remembered filter that no longer exists is read, applied, then cleared with its own line and its stored value`() = within {
        remember("app:signal")

        val vm = newVm()
        // The clear line is only ever written for a chip that was in the state: it is the proof that the remembered filter was applied.
        until("the clear is logged") { clearLines() == 1 }
        until("the stored filter is cleared") { prefs.getHomeAppFilter() == null }
        vm.uiState.first { it.hasLoaded }
        ShadowLooper.idleMainLooper()

        assertNull(vm.uiState.value.appFilter)
        // Exactly one write ever reached the preference: the removal. Not vacuous: the list is non-empty and null is its only element.
        assertEquals("the load writes only the removal of the stale filter", listOf<String?>(null), writes)
    }

    @Test fun `with nothing remembered the load writes nothing, and a user's choice is written as chosen`() = within {
        val vm = newVm()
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
        val vm = newVm()
        vm.uiState.first { it.hasLoaded }
        vm.listing.first { it.basis == HomeListing.Basis.Loaded }

        assertFalse(ListingThreadProbe.sawMainThread)
    }


    @Test fun `a date filter whose day no longer exists is cleared by the listing check`() = within {
        val vm = newVm()
        vm.listing.first { it.basis == HomeListing.Basis.Loaded }

        vm.setDateFilter("1999-01-01")

        until("the missing day is cleared") { vm.uiState.value.dateFilter == null }
    }

    @Test fun `the remembered filter is applied once, never again on a later reload`() = within {
        remember("app:signal")
        val vm = newVm()
        until("the first load applied the remembered filter and cleared it") {
            clearLines() == 1 && vm.uiState.value.hasLoaded && !vm.uiState.value.isLoading && vm.uiState.value.appFilter == null
        }

        // Subscribed before the second load, so a chip that came back could not slip past unseen; the clear count catches a conflated one.
        val sightings = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch { vm.uiState.collect { sightings += it.appFilter } }
        try {
            vm.refresh()
            until("the second load is done") { !vm.uiState.value.isLoading && vm.uiState.value.hasLoaded }
            delay(300)

            assertEquals("the second load must not bring the remembered chip back", emptyList<String?>(), sightings.filterNotNull())
            assertEquals("a chip brought back would have been cleared (and logged) a second time", 1, clearLines())
            assertNull(prefs.getHomeAppFilter())
        } finally {
            watcher.cancel()
        }
    }

    @Test fun `a stale chip is kept while the catalog is seeding and cleared once it settles`() = within {
        CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.STARTED)
        prefs.setHomeAppFilter("app:signal")
        val vm = newVm()
        vm.listing.first { it.basis == HomeListing.Basis.Loaded }
        delay(500)

        assertNull("seeding: the chip is not judged", vm.listing.value.invalidAppFilter)
        assertEquals("app:signal", vm.uiState.value.appFilter)
        assertEquals("app:signal", prefs.getHomeAppFilter())

        CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.DONE)

        until("settled: the chip is cleared") { vm.uiState.value.appFilter == null }
    }

    @Test fun `a throw inside the build keeps the previous listing, logs it, and the next input builds again`() = within {
        val vm = newVm()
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
