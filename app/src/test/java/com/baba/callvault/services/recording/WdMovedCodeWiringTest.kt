/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbSettingsFault
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.JoinToggleMarker
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/**
 * G04-A0 (BabApps #434): the Wireless debugging observer and the settle step now live in WdChangeHandler.kt and
 * WdOffSettler.kt. This proves the keep-alive is still wired to them end to end: registering the watchers makes a real
 * switch change reach the moved handler (a pending user-off appears), and the moved settle step then runs and ends it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdMovedCodeWiringTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val cr get() = app.contentResolver

    @Before
    fun setUp() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(app).setWirelessDebuggingTurnedOffByUser(false)
        AdbSettingsFault.set(app, true)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } returns "0"
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        RecorderConnection.onBinderReceived(recorder)
        com.baba.callvault.integrations.adb.WdLedger.current().resetForNewBoot()
        AdbShell.userOffPending.clear()
        JoinToggleMarker(app).clear()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        JoinToggleMarker(app).clear()
        AdbShell.userOffPending.clear()
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return true
            Thread.sleep(25)
        }
        return condition()
    }

    @Test
    fun `a switch change reaches the moved handler through the registered observer and the moved settle step ends it`() {
        val service = Robolectric.buildService(DaemonKeepAliveService::class.java).get()
        DaemonKeepAliveService::class.java.getDeclaredMethod("registerAdbWatchers").apply { isAccessible = true }.invoke(service)

        // The baseline read (queued first on the watch thread) has seen "off"; forget it so the change below is a first off.
        val watch = DaemonKeepAliveService::class.java.getDeclaredField("wdWatch").apply { isAccessible = true }.get(service) as WdWatchThread
        val baselineDone = java.util.concurrent.CountDownLatch(1)
        watch.post(Runnable { baselineDone.countDown() })
        assertTrue("the baseline read finished", baselineDone.await(10, java.util.concurrent.TimeUnit.SECONDS))
        DaemonKeepAliveService::class.java.getDeclaredField("lastSeenWirelessDebuggingOn").apply { isAccessible = true }.set(service, null)

        val uri = Settings.Global.getUriFor("adb_wifi_enabled")
        assertTrue("the service registered its observer on the switch", shadowOf(cr).getContentObservers(uri).isNotEmpty())
        cr.notifyChange(uri, null)

        assertTrue("the observer reached the handler: a user-off is waiting for its verdict", waitFor(10_000) { AdbShell.userOffPending.isPending() })
        // Robolectric's clock is fake on every thread, so the settle window is advanced rather than waited for.
        // The pending mark is set BEFORE the evidence read and the settle step is posted after it, so one advance of 3 s can come too early: advance again until the step has run.
        assertTrue("the settle step ran and finished the verdict", waitFor(15_000) {
            shadowOf(watch.handler()!!.looper).idleFor(java.time.Duration.ofSeconds(3))
            !AdbShell.userOffPending.isPending()
        })

        DaemonKeepAliveService::class.java.getDeclaredMethod("unregisterAdbWatchers").apply { isAccessible = true }.invoke(service)
        assertFalse(AdbShell.userOffPending.isPending())
    }
}
