/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemProperties

/**
 * G04-A (BabApps #434, N2-069): on a build that redacts `adb_wifi_enabled` a 0 is not an off. The two places that took the app's own read as
 * the truth, the read-back after our own ON and the revival input, now ask the shell. The raw 0 stays in Settings while the shell says 1,
 * which is exactly what the redaction looks like from the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdRedactedReadWiringTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val cr get() = app.contentResolver
    private lateinit var recorder: IRecorderService
    private var shellSaysWd = "0"

    @Before
    fun setUp() {
        AdbShell.forgetTraceGatesForTest() // the gates are process-wide and Robolectric never refills their windows (round 4)
        app.getSharedPreferences("cv_adb_write_block", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        AdbSettingsFault.set(app, true)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0) // what a redacting build shows the app, whatever the truth
        BoundedCall.forgetForTest()
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { shellSaysWd }
        every { recorder.diagnosticDump("setting_adb_enabled", any()) } returns "1"
        every { recorder.setDebuggingSetting("adb_wifi_enabled", "1") } answers { shellSaysWd = "1"; "ok" }
        RecorderConnection.forceClear("test setup")
        RecorderConnection.onBinderReceived(recorder)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        ShadowSystemProperties.override("init.svc.adbd", "stopped")
    }

    @After
    fun tearDown() {
        AdbShell.forgetTraceGatesForTest() // leave the fork clean for the next class
        RecorderConnection.forceClear("test teardown")
        AdbSettingsFault.set(app, false)
        ShadowSystemProperties.override("init.svc.adbd", "")
    }

    private fun events() = UsbDebuggingEvents.readForReport(app).orEmpty()

    @Test
    fun `the revival reads Wireless debugging through the shell, a hidden on is on`() {
        shellSaysWd = "1"
        AdbShell.reviveAdbdIfStopped(app, "test")
        val line = events().lines().firstOrNull { it.contains("cannot") || it.contains("leaving the switches alone") }.orEmpty()
        assertTrue(events(), line.contains("wd=true"))
    }

    @Test
    fun `the revival carries an unreadable switch as its own input, not as off`() {
        RecorderConnection.forceClear("no recorder to ask")
        AdbShell.reviveAdbdIfStopped(app, "test")
        val line = events().lines().firstOrNull { it.contains("cannot") || it.contains("leaving the switches alone") }.orEmpty()
        assertTrue(events(), line.contains("wd=false (unreadable)"))
    }

    @Test
    fun `a hidden on after our own write is not Android putting it back off`() {
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        WirelessDebuggingReading.recordOff(app, nonUser = true)
        shellSaysWd = "0" // off when asked first; our write flips it, and the app still reads 0 (redacted)
        ShadowSystemProperties.override("init.svc.adbd", "running")
        val refused = java.util.concurrent.atomic.AtomicBoolean(false)
        // Past the read-back the search for the connect port starts, and Robolectric has no NSD service to browse with: that throw is "got past it".
        val outcome = runCatching { RefusalCapture.around(refused) { AdbShell.connectViaWirelessDebuggingWithReason(app) } }
        assertNotEquals(events(), AdbShell.BaseConnect.WIRELESS_DEBUGGING_REFUSED, outcome.getOrNull())
        assertEquals("no refusal was reported to the caller", false, refused.get())
        assertEquals("the shell says it is on", "1", shellSaysWd)
    }
}
