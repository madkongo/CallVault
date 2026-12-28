/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.updates

import android.app.Application
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** BabApps #563 round 4: the banner's wording is refreshed when the network changes, not only when the job's state does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateNetworkWatchTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val connectivity get() = shadowOf(app.getSystemService(ConnectivityManager::class.java))
    private val changes = AtomicInteger()
    private val reads = java.util.concurrent.CopyOnWriteArrayList<UpdateNetworkRead>()

    private fun watch() = UpdateNetworkWatch(app) { reads.add(it); changes.incrementAndGet() }

    private fun caps(vararg have: Int): android.net.NetworkCapabilities = io.mockk.mockk {
        io.mockk.every { hasCapability(any()) } answers { firstArg<Int>() in have }
    }

    @Test fun `start registers one default-network callback and stop removes it`() {
        val watch = watch()

        watch.start()
        assertEquals(1, connectivity.networkCallbacks.size)
        watch.stop()

        assertEquals(0, connectivity.networkCallbacks.size)
    }

    @Test fun `a network change calls back, and nothing is called after stop`() {
        val watch = watch()
        watch.start()
        val callback = connectivity.networkCallbacks.single()
        val network = app.getSystemService(ConnectivityManager::class.java).activeNetwork

        callback.onCapabilitiesChanged(network!!, caps(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET))
        callback.onLost(network)
        assertEquals(2, changes.get())

        watch.stop()
        callback.onLost(network)
        assertEquals("a stopped watch says nothing", 2, changes.get())
    }

    @Test fun `starting twice registers once, and a second stop is harmless`() {
        val watch = watch()
        watch.start()
        watch.start()

        assertEquals(1, connectivity.networkCallbacks.size)
        watch.stop()
        watch.stop()
        assertEquals(0, connectivity.networkCallbacks.size)
    }

    @Test fun `a stop that lands before the start has run wins - nothing is registered afterwards`() {
        val watch = watch()

        watch.stop() // the view model is cleared while the registration is still queued
        watch.start()

        assertEquals(0, connectivity.networkCallbacks.size)
    }

    @Test fun `the reading comes from the capabilities the callback was given, and a lost network reads as none`() {
        val watch = watch()
        watch.start()
        val callback = connectivity.networkCallbacks.single()
        val network = app.getSystemService(ConnectivityManager::class.java).activeNetwork!!
        val internet = android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
        val unmetered = android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED

        callback.onCapabilitiesChanged(network, caps(internet, unmetered))
        callback.onCapabilitiesChanged(network, caps(internet))
        callback.onLost(network)

        assertEquals(listOf(UpdateNetworkRead.UNMETERED, UpdateNetworkRead.METERED, UpdateNetworkRead.NONE), reads.toList())
    }

    @Test fun `a network that merely became available says nothing until its capabilities arrive`() {
        val watch = watch()
        watch.start()
        val callback = connectivity.networkCallbacks.single()

        callback.onAvailable(app.getSystemService(ConnectivityManager::class.java).activeNetwork!!)

        assertEquals(0, changes.get())
    }

    @Test fun `the loss of a network that is no longer the default says nothing`() {
        val watch = watch()
        watch.start()
        val callback = connectivity.networkCallbacks.single()
        val wifi = org.robolectric.shadows.ShadowNetwork.newInstance(101)
        val mobile = org.robolectric.shadows.ShadowNetwork.newInstance(102)
        val internet = android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET

        callback.onCapabilitiesChanged(wifi, caps(internet, android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        callback.onAvailable(mobile) // the handover: the new default is announced first
        callback.onCapabilitiesChanged(mobile, caps(internet))
        callback.onLost(wifi) // the old one goes away after

        assertEquals(listOf(UpdateNetworkRead.UNMETERED, UpdateNetworkRead.METERED), reads.toList())

        callback.onLost(mobile)
        assertEquals("the loss of the current default reads as none", UpdateNetworkRead.NONE, reads.last())
    }

    // --- the banner's feed: registered only while an install job is unfinished ----------------------------------------------------

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private fun feedScope() = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())

    private fun jobs() = androidx.work.WorkManager.getInstance(app).getWorkInfosForUniqueWork(UpdateScheduler.INSTALL_WORK_NAME).get()

    @Test fun `the banner watches the network only while an install job is unfinished`() = kotlinx.coroutines.runBlocking {
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val scope = feedScope()
        val feed = UpdateBannerWaitFeed(app, scope) { }
        assertEquals("no job, no callback", 0, connectivity.networkCallbacks.size)

        feed.onJobs(emptyList())
        assertEquals(0, connectivity.networkCallbacks.size)

        UpdateScheduler.enqueueInstallNow(app, UpdateDownloadNetwork.WIFI_ONLY)
        feed.onJobs(jobs())
        assertEquals("a queued job is watched", 1, connectivity.networkCallbacks.size)

        feed.onJobs(jobs())
        assertEquals("the same job again registers nothing more", 1, connectivity.networkCallbacks.size)

        androidx.work.WorkManager.getInstance(app).cancelUniqueWork(UpdateScheduler.INSTALL_WORK_NAME).result.get()
        feed.onJobs(jobs())
        assertEquals("a finished job releases the callback", 0, connectivity.networkCallbacks.size)

        UpdateScheduler.enqueueInstallNow(app, UpdateDownloadNetwork.WIFI_ONLY)
        feed.onJobs(jobs())
        assertEquals("a new tap watches again", 1, connectivity.networkCallbacks.size)

        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        scope.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.join() }
        assertEquals("clearing the view model leaves no callback", 0, connectivity.networkCallbacks.size)
    }

    @Test fun `once the watch has delivered a reading, the job's change does not read the network again`() = kotlinx.coroutines.runBlocking {
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val scope = feedScope()
        val reads = AtomicInteger()
        val feed = UpdateBannerWaitFeed(app, scope, readNetwork = { reads.incrementAndGet(); UpdateNetworkRead.UNMETERED }) { }
        UpdateScheduler.enqueueInstallNow(app, UpdateDownloadNetwork.WIFI_ONLY)

        feed.onJobs(jobs())
        assertEquals("no callback delivered yet: asked once", 1, reads.get())

        connectivity.networkCallbacks.single().onCapabilitiesChanged(
            org.robolectric.shadows.ShadowNetwork.newInstance(7),
            caps(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET),
        )
        feed.onJobs(jobs())
        feed.onJobs(jobs())

        assertEquals("the watch's reading stands in for the binder call", 1, reads.get())
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        scope.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.join() }
    }

    @Test fun `a scope that ended before the feed's unregister was dispatched still closes the feed, so a later job registers nothing`() = kotlinx.coroutines.runBlocking {
        workManagerRule.start(androidx.work.Configuration.Builder().setExecutor(androidx.work.testing.SynchronousExecutor()).build())
        val scope = feedScope()
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel() // the view model is cleared before the feed's coroutine ever ran
        val feed = UpdateBannerWaitFeed(app, scope) { }
        UpdateScheduler.enqueueInstallNow(app, UpdateDownloadNetwork.WIFI_ONLY)

        feed.onJobs(jobs())

        // The close runs on the IO dispatcher: wait (bounded) for it. A feed whose close never ran leaves its callback registered for good.
        val deadline = System.nanoTime() + 5_000_000_000L
        while (connectivity.networkCallbacks.size != 0 && System.nanoTime() < deadline) kotlinx.coroutines.delay(20)
        assertEquals("no callback is left behind", 0, connectivity.networkCallbacks.size)
    }
}
