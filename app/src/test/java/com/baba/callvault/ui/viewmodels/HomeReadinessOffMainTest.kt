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
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.recordings.CatalogSeed
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.ShizukuStatusRead
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.baba.callvault.testing.ViewModelScopes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
 * BabApps #505 (the remaining ANR): Home's readiness recompute ran on the main looper and, in Shizuku mode, pinged the Shizuku
 * binder there (SetupPrerequisites.missing -> shizukuStatus -> Shizuku.pingBinder), so a stopped server froze the app. With a fake
 * Shizuku whose ping blocks, no Shizuku binder call may run on the main thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeReadinessOffMainTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val hung = CountDownLatch(1)
    private val pingOnMain = CopyOnWriteArrayList<Boolean>()
    private val pinged = CountDownLatch(1)
    private var vm: HomeViewModel? = null

    @Before fun setUp() {
        workManager.start(androidx.work.Configuration.Builder().setExecutor { }.build())
        Dispatchers.setMain(Dispatchers.Unconfined)
        BoundedCall.forgetForTest()
        ShizukuStatusRead.forgetForTest()
        runBlocking { CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.DONE) }
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        mockkStatic(Shizuku::class)
        every { Shizuku.checkSelfPermission() } returns PackageManager.PERMISSION_GRANTED
        every { Shizuku.pingBinder() } answers {
            pingOnMain += (Looper.myLooper() == Looper.getMainLooper())
            pinged.countDown()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while (hung.count > 0 && System.nanoTime() < until) { try { hung.await(1, TimeUnit.SECONDS) } catch (_: InterruptedException) { } }
            false
        }
    }

    @After fun tearDown() {
        hung.countDown()
        ViewModelScopes.end(vm) // after the latch is released, so the hung read can end; joined before resetMain
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        unmockkAll()
        ShizukuStatusRead.forgetForTest()
        BoundedCall.forgetForTest()
        Dispatchers.resetMain()
    }

    @Test fun `Home's readiness recompute with a hung Shizuku server never calls the binder on the main thread`() {
        vm = HomeViewModel(app) // the recompute is triggered by construction; the test thread is the main thread
        pinged.await(10, TimeUnit.SECONDS)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        assertEquals("a Shizuku binder call ran on the main thread", emptyList<Boolean>(), pingOnMain.filter { it })
    }

    @Test fun `no ui or viewmodel source reads Shizuku's binder itself`() {
        val ui = listOf("app/src/main/java", "src/main/java").map { File("$it/com/baba/callvault/ui") }.first { it.exists() }
        val banned = listOf("Shizuku.pingBinder(", "Shizuku.checkSelfPermission(", "ShizukuBackend.isRunning(", "ShizukuBackend.hasPermission(", "RecorderBackend.shizukuStatus(", "ShizukuBackend.probe(")
        val offenders = ui.walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.readText().let { text -> banned.any { text.contains(it) } } }
            .map { it.name }.toList()
        assertTrue("ui/ code calls a Shizuku binder directly: $offenders", offenders.isEmpty())
    }
}
