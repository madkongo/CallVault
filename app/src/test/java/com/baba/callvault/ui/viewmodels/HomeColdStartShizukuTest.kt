/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.health.SetupHealth
import com.baba.callvault.data.recordings.CatalogSeed
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.ShizukuStatusRead
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.baba.callvault.testing.ViewModelScopes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku

/**
 * BabApps #505 r3 (N1): a cold start in Shizuku mode with a stopped server never paints READY, and the setup sweep (which moves the
 * observation window forward when not ready) runs only from an exact recompute, never with a guessed isReady.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeColdStartShizukuTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val seen = CopyOnWriteArrayList<HomeViewModel.HomeStatus>()
    private val sweptReady = CopyOnWriteArrayList<Boolean>()
    private val swept = CountDownLatch(1)
    private var vm: HomeViewModel? = null
    private val collectorScope = CoroutineScope(Dispatchers.Unconfined)

    @Before fun setUp() {
        workManager.start(androidx.work.Configuration.Builder().setExecutor { }.build())
        Dispatchers.setMain(Dispatchers.Unconfined)
        BoundedCall.forgetForTest()
        ShizukuStatusRead.forgetForTest()
        runBlocking { CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.DONE) }
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        mockkStatic(Shizuku::class)
        every { Shizuku.checkSelfPermission() } returns PackageManager.PERMISSION_DENIED
        every { Shizuku.pingBinder() } returns false // a stopped server
        mockkStatic("com.baba.callvault.ui.viewmodels.HomeSetupSweepKt")
        every { sweepHomeSetupHealth(any(), any(), any()) } answers { sweptReady += thirdArg<Boolean>(); swept.countDown(); SetupHealth.Unverified }
    }

    @After fun tearDown() {
        collectorScope.cancel()
        ViewModelScopes.end(vm) // joined, not just cancelled, before resetMain
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        unmockkAll()
        ShizukuStatusRead.forgetForTest()
        BoundedCall.forgetForTest()
        Dispatchers.resetMain()
    }

    @Test fun `a cold start with a stopped Shizuku never shows READY and never sweeps with a guessed ready`() {
        val model = HomeViewModel(app).also { vm = it }
        model.uiState.onEach { seen += it.status }.launchIn(collectorScope)
        model.refresh()
        assertTrue("the sweep must run (from the exact status)", swept.await(30, TimeUnit.SECONDS))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        assertTrue("Home painted READY with no evidence: $seen", seen.none { it == HomeViewModel.HomeStatus.READY })
        assertEquals("the sweep ran with isReady=true: $sweptReady", emptyList<Boolean>(), sweptReady.filter { it })
    }
}
