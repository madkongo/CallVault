/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbSettingsFault
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.JoinToggleMarker
import com.baba.callvault.integrations.adb.ShutdownWdHook
import com.baba.callvault.integrations.adb.ShutdownWdReceiver
import com.baba.callvault.integrations.adb.ShutdownWdRecord
import com.baba.callvault.integrations.adb.ShutdownWindow
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * BabApps #408 (G2): a phone that switches Wireless debugging off while shutting down must not have that off held as the
 * user's. Runs the real receiver, the real observer handler of the real service, the real settle step and the real after-boot path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShutdownOffAttributionTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val cr get() = app.contentResolver
    private lateinit var recorder: IRecorderService

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_adb_write_block", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ShutdownWindow.close(app)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(app).setWirelessDebuggingTurnedOffByUser(false)
        AdbSettingsFault.set(app, true) // redacted as on QPR3: the proof is what decides
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        Settings.Global.putInt(cr, "boot_count", 5)
        recorder = mockk(relaxed = true)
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
        ShutdownWindow.close(app)
        AdbShell.userOffPending.clear()
    }

    private fun observerHandler(service: DaemonKeepAliveService) =
        DaemonKeepAliveService::class.java.getDeclaredMethod("handleWirelessDebuggingChange").apply { isAccessible = true }.invoke(service)

    private fun events() = UsbDebuggingEvents.readForReport(app).orEmpty()

    private fun shutdownBroadcast() = ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))

    @Test
    fun `an off the observer sees after the shutdown broadcast is Android's, no user verdict waits and the proof is recorded`() {
        shutdownBroadcast()
        observerHandler(Robolectric.buildService(DaemonKeepAliveService::class.java).get())
        assertFalse(AdbShell.userOffPending.isPending())
        assertFalse(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
        assertTrue("the restore rules may switch it on again", WirelessDebuggingReading.userStateProven(app))
        assertTrue(events(), events().contains("went off while the phone was shutting down"))
    }

    @Test
    fun `the window is durable, it still holds after the process lost its memory`() {
        shutdownBroadcast()
        assertTrue(ShutdownWindow.isOpen(app, nowMs = android.os.SystemClock.elapsedRealtime()))
        // A new process: only the stored copy is left.
        ShutdownWindow.forgetMemoryForTest()
        assertTrue(ShutdownWindow.isOpen(app))
    }

    @Test
    fun `the window closes after a minute and for another boot`() {
        ShutdownWindow.open(app, nowMs = 1_000L)
        assertTrue(ShutdownWindow.isOpen(app, nowMs = 1_000L + ShutdownWindow.WINDOW_MS))
        assertFalse(ShutdownWindow.isOpen(app, nowMs = 1_001L + ShutdownWindow.WINDOW_MS))
        ShutdownWindow.forgetMemoryForTest()
        Settings.Global.putInt(cr, "boot_count", 6)
        assertFalse("a later boot", ShutdownWindow.isOpen(app, nowMs = 1_500L))
    }

    @Test
    fun `without a shutdown the same off is the user's (control)`() {
        observerHandler(Robolectric.buildService(DaemonKeepAliveService::class.java).get())
        assertTrue(AdbShell.userOffPending.isPending())
        assertFalse(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `an off long after the window is the user's even in the same boot`() {
        ShutdownWindow.open(app, nowMs = android.os.SystemClock.elapsedRealtime())
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(2)) // two minutes later
        observerHandler(Robolectric.buildService(DaemonKeepAliveService::class.java).get())
        assertTrue(AdbShell.userOffPending.isPending())
    }

    private fun savedShutdown(before: Int?, decision: String = "LEAVE_ALREADY_ON") =
        ShutdownWdRecord.save(app, ShutdownWdRecord(bootCount = 5, atMs = System.currentTimeMillis() - 60_000L, before = before, decision = decision, after = null))

    /** The phone has rebooted and the keep-alive's watch has just started: the state the first look after boot runs in. */
    private fun bootedAndWatching() {
        Settings.Global.putInt(cr, "boot_count", 6)
        WirelessDebuggingReading.onWatchersRegistered(app)
    }

    @Test
    fun `found off at the first look after boot, on at shutdown and nothing seen, counts as Android's`() {
        savedShutdown(before = 1)
        bootedAndWatching()
        assertFalse(WirelessDebuggingReading.userStateProven(app))
        assertNotNull(ShutdownWdHook.reportAfterBoot(app, readWd = { 0 }))
        assertTrue(WirelessDebuggingReading.userStateProven(app))
        assertTrue(events(), events().contains("decision ANDROID_SHUTDOWN"))
        assertFalse(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
    }

    @Test
    fun `a user off the observer could not read, before the recorder came up, is not overwritten by the shutdown proof`() {
        savedShutdown(before = 1)
        bootedAndWatching()
        WirelessDebuggingReading.onUnreadableChange(app) // the user switched it off; nothing could read it (recordOff(nonUser=false))
        ShutdownWdHook.reportAfterBoot(app, readWd = { 0 })
        assertFalse(WirelessDebuggingReading.userStateProven(app))
        assertTrue(events(), events().contains("NOT_PROVEN"))
    }

    @Test
    fun `before the watch has started there is no first look to vouch, and the record waits for it`() {
        savedShutdown(before = 1)
        Settings.Global.putInt(cr, "boot_count", 6)
        assertNotNull(ShutdownWdHook.reportAfterBoot(app, readWd = { 0 }))
        assertFalse(WirelessDebuggingReading.userStateProven(app))
        assertNotNull("kept for the watch's own first look", ShutdownWdRecord.load(app))
        WirelessDebuggingReading.onWatchersRegistered(app)
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertTrue(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `a gap in the watch drops a proof taken before it`() {
        savedShutdown(before = 1)
        bootedAndWatching()
        ShutdownWdHook.reportAfterBoot(app, readWd = { 0 })
        assertTrue(WirelessDebuggingReading.userStateProven(app))
        assertTrue("the earlier watch never stopped: a gap in this boot", WirelessDebuggingReading.onWatchersRegistered(app))
        assertFalse(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `a proof has no timer, it holds 31 minutes later while the watch runs, and a gap still drops it`() {
        savedShutdown(before = 1)
        bootedAndWatching()
        ShutdownWdHook.reportAfterBoot(app, readWd = { 0 })
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(31))
        assertTrue(WirelessDebuggingReading.userStateProven(app))
        assertTrue(WirelessDebuggingReading.onWatchersRegistered(app)) // a gap
        assertFalse(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `a phone without boot_count gets no shutdown proof`() {
        Settings.Global.putInt(cr, "boot_count", -1)
        ShutdownWdRecord.save(app, ShutdownWdRecord(bootCount = -1, atMs = 1L, before = 1, decision = "LEAVE_ALREADY_ON", after = null))
        WirelessDebuggingReading.onWatchersRegistered(app)
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertFalse(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `the two entry points deciding at once take one decision`() {
        savedShutdown(before = 1)
        bootedAndWatching()
        val go = java.util.concurrent.CountDownLatch(1)
        val threads = listOf(
            Thread { go.await(); ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF) },
            Thread { go.await(); ShutdownWdHook.reportAfterBoot(app, readWd = { 0 }) },
        ).onEach { it.start() }
        go.countDown(); threads.forEach { it.join(10_000) }
        assertEquals(1, Regex("decision ANDROID_SHUTDOWN").findAll(events()).count())
        assertTrue(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `with no recorder the first look uses the app's own read and records the proof`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false) // a build whose app read is truthful
        savedShutdown(before = 1)
        bootedAndWatching()
        val state = WirelessDebuggingReading.stateWithRetry(app, attempts = 1, pauseMs = 0)
        assertEquals(WdState.OFF, state)
        ShutdownWdHook.firstLookAfterBoot(app, state)
        assertTrue(events(), events().contains("decision ANDROID_SHUTDOWN"))
        assertFalse(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
    }

    @Test
    fun `on a redacting build with no recorder the first look is unknown, logged, and gives no proof`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        savedShutdown(before = 1) // the debug fault is on: the app's read is redacted
        bootedAndWatching()
        val state = WirelessDebuggingReading.stateWithRetry(app, attempts = 1, pauseMs = 0)
        assertEquals(WdState.UNKNOWN, state)
        ShutdownWdHook.firstLookAfterBoot(app, state)
        assertFalse(WirelessDebuggingReading.userStateProven(app))
        assertTrue(events(), events().contains("NOT_PROVEN") && events().contains("could not be read"))
    }

    @Test
    fun `the real baseline of the keep-alive takes the first look`() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(app, false)
        savedShutdown(before = 1)
        Settings.Global.putInt(cr, "boot_count", 6) // the baseline itself registers the watch
        val service = Robolectric.buildService(DaemonKeepAliveService::class.java).get()
        DaemonKeepAliveService::class.java.getDeclaredMethod("baselineWirelessDebugging").apply { isAccessible = true }.invoke(service)
        assertTrue(events(), WirelessDebuggingReading.firstLookDone(app))
        assertTrue(events(), events().contains("decision ANDROID_SHUTDOWN"))
    }

    @Test
    fun `off after boot but the user's flag is set means no proof`() {
        savedShutdown(before = 1)
        AppPreferences(app).setWirelessDebuggingTurnedOffByUser(true)
        bootedAndWatching()
        ShutdownWdHook.reportAfterBoot(app, readWd = { 0 })
        assertFalse(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `off after boot but it was already off at shutdown means no proof`() {
        savedShutdown(before = 0)
        bootedAndWatching()
        ShutdownWdHook.reportAfterBoot(app, readWd = { 0 })
        assertFalse(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `on after boot needs no proof and no proof is recorded`() {
        savedShutdown(before = 1)
        bootedAndWatching()
        ShutdownWdHook.reportAfterBoot(app, readWd = { 1 })
        assertFalse(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `a user change the observer sees after the first look replaces the boot proof`() {
        savedShutdown(before = 1)
        bootedAndWatching()
        ShutdownWdHook.reportAfterBoot(app, readWd = { 0 })
        assertTrue(WirelessDebuggingReading.userStateProven(app))
        WirelessDebuggingReading.recordOff(app, nonUser = false) // the observer saw an off nobody explains
        assertFalse(WirelessDebuggingReading.userStateProven(app))
    }

    @Test
    fun `an off recorded for another boot is no proof`() {
        savedShutdown(before = 1)
        bootedAndWatching()
        ShutdownWdHook.reportAfterBoot(app, readWd = { 0 })
        Settings.Global.putInt(cr, "boot_count", 7)
        assertFalse(WirelessDebuggingReading.userStateProven(app))
    }
}
