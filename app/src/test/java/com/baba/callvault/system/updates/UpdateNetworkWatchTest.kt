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
import org.junit.Assert.assertEquals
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

    private fun watch() = UpdateNetworkWatch(app) { changes.incrementAndGet() }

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

        callback.onAvailable(network!!)
        callback.onLost(network)
        assertEquals(2, changes.get())

        watch.stop()
        callback.onAvailable(network)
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
}
