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
 * Review of the #143 + #407 merge: while a join-toggle marker is pending, an OFF is ours however late the observer's shell
 * read delivers it (the worst case of three tries of a 3 s read with 0.7 s pauses and a 2 s queue is about 16 s). Runs the
 * real observer handler of the real service.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdObserverOwnOffTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val cr get() = app.contentResolver

    @Before
    fun setUp() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(app).setWirelessDebuggingTurnedOffByUser(false)
        AdbSettingsFault.set(app, true) // the app's own read is redacted as on QPR3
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

    private fun runObserverHandler() {
        val service = Robolectric.buildService(DaemonKeepAliveService::class.java).get()
        DaemonKeepAliveService::class.java.getDeclaredMethod("handleWirelessDebuggingChange").apply { isAccessible = true }.invoke(service)
    }

    @Test
    fun `an off delivered about 16 s late while a join toggle is pending is ours, not the user's`() {
        assertTrue(JoinToggleMarker(app).begin(priorEnabledByUs = false, nowMs = System.currentTimeMillis() - 16_000L))
        runObserverHandler()
        assertFalse("no user-off verdict is waiting", AdbShell.userOffPending.isPending())
    }

    @Test
    fun `the same off with no pending toggle is judged the user's`() {
        runObserverHandler()
        assertTrue(AdbShell.userOffPending.isPending())
    }

    @Test
    fun `an off long after the toggle began is the user's even though the marker is still pending`() {
        assertTrue(JoinToggleMarker(app).begin(priorEnabledByUs = false, nowMs = System.currentTimeMillis() - 90_000L))
        runObserverHandler()
        assertTrue(AdbShell.userOffPending.isPending())
    }
}
