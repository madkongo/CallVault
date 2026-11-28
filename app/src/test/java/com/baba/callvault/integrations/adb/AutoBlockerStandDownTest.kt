/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.content.pm.PackageInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowSystemProperties

/**
 * BabApps #418 through the real sites: the revival (AdbShell.reviveAdbdIfStopped) and the switch-on
 * (AdbShell.enableWirelessDebugging) with a live (mock) recorder that would accept any write, and adbd that stays stopped as
 * it does under Samsung Auto Blocker. Nothing replaces a decision under test; only the key read is faked (the debug fault).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoBlockerStandDownTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver
    private val recorderWrites = mutableListOf<Pair<String, String>>()
    private lateinit var recorder: IRecorderService

    /** Robolectric's clock stands still, and the revival waits for adbd against it: this moves it on, as time would. */
    @Volatile private var pumping = true
    private val clockPump = Thread {
        while (pumping) {
            ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(500))
            try { Thread.sleep(25) } catch (_: InterruptedException) { return@Thread }
        }
    }.apply { isDaemon = true; name = "test-clock-pump" }

    @Before
    fun setUp() {
        AdbShell.forgetTraceGatesForTest() // the gates are process-wide and Robolectric never refills their windows (round 4)
        pumping = true
        clockPump.start()
        context.getSharedPreferences(AutoBlockerStore.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("cv_adb_write_block", Context.MODE_PRIVATE).edit().clear().commit()
        AutoBlocker.forgetLogStateForTest()
        BoundedCall.forgetForTest()
        AdbShell.forgetFirstOwnOnWriteForTest()
        com.baba.callvault.integrations.adb.WdLedger.current().resetForNewBoot()
        AdbSettingsWriter.forgetLogThinningForTest()
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
        shadowOf(context as android.app.Application).grantPermissions(
            android.Manifest.permission.WRITE_SECURE_SETTINGS, android.Manifest.permission.POST_NOTIFICATIONS,
        )
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        Settings.Global.putInt(cr, "adb_enabled", 0)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setWirelessDebuggingEnabledByUs(false)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(false)
        recorderWrites.clear()
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { Settings.Global.getInt(cr, "adb_wifi_enabled", 0).toString() }
        every { recorder.diagnosticDump("setting_adb_enabled", any()) } answers { Settings.Global.getInt(cr, "adb_enabled", 0).toString() }
        every { recorder.setDebuggingSetting(any(), any()) } answers { recorderWrites += firstArg<String>() to secondArg<String>(); "ok" }
        RecorderConnection.forceClear("test setup")
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
        ShadowSystemProperties.override("init.svc.adbd", "stopped")
        ShadowSystemProperties.override("service.adb.tcp.port", "")
    }

    @After
    fun tearDown() {
        AdbShell.forgetTraceGatesForTest() // leave the fork clean for the next class
        pumping = false
        clockPump.interrupt()
        AutoBlockerFault.set(context, null)
        RecorderConnection.forceClear("test teardown")
        ShadowSystemProperties.override("init.svc.adbd", "")
    }

    private fun events() = UsbDebuggingEvents.readForReport(context).orEmpty()

    private fun wd() = Settings.Global.getInt(cr, "adb_wifi_enabled", -1)

    @Test
    fun `with Auto Blocker on the switch-on writes nothing and says so in the always-on log`() {
        RecorderConnection.onBinderReceived(recorder)
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertEquals(emptyList<Pair<String, String>>(), recorderWrites)
        assertEquals(0, wd())
        assertFalse(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
        assertTrue(events(), events().contains("Auto Blocker"))
    }

    @Test
    fun `with Auto Blocker off the same switch-on writes as before`() {
        RecorderConnection.onBinderReceived(recorder)
        AutoBlockerFault.set(context, AutoBlockerFault.OFF)
        assertTrue(AdbShell.enableWirelessDebugging(context))
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
    }

    @Test
    fun `the revival does not write or cycle while Auto Blocker is on`() {
        RecorderConnection.onBinderReceived(recorder)
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertEquals(AdbdRevival.NOTHING, AdbShell.reviveAdbdIfStopped(context, "test"))
        assertEquals(emptyList<Pair<String, String>>(), recorderWrites)
        assertTrue(events(), events().contains("AUTO_BLOCKER") || events().contains("Auto Blocker"))
    }

    @Test
    fun `a switch-on of ours that adbd does not follow is only a symptom, so the message changes and the revival keeps running (H1)`() {
        // The key cannot be read here, the phone has the package, and adbd stays stopped after our own successful write.
        // A network prompt, a slow adbd or a Wi-Fi drop produce the same evidence, so nothing may stand down on it.
        shadowOf(context.packageManager).installPackage(PackageInfo().apply { packageName = AutoBlocker.PACKAGE })
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        RecorderConnection.onBinderReceived(recorder)

        assertEquals(AdbdRevival.ENABLE_WIRELESS_DEBUGGING, AdbShell.reviveAdbdIfStopped(context, "first"))
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
        assertEquals(AutoBlockerVerdict.INFERRED, AutoBlocker.verdict(context))
        assertFalse(AutoBlocker.isBlocking(context))
        assertTrue(events(), events().contains("Auto Blocker symptom"))

        recorderWrites.clear()
        assertEquals("the revival goes on under its own back-offs", AdbdRevival.ENABLE_WIRELESS_DEBUGGING, AdbShell.reviveAdbdIfStopped(context, "second"))
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
    }

    @Test
    fun `the paired off stands the revival and the switch-on down, and the key observer or the expiry lets them resume (H1)`() {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply { packageName = AutoBlocker.PACKAGE })
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        RecorderConnection.onBinderReceived(recorder)
        AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true)
        AutoBlocker.noteSwitchEvent(isUsb = false, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true)

        assertEquals(AdbdRevival.NOTHING, AdbShell.reviveAdbdIfStopped(context, "paired"))
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertEquals(emptyList<Pair<String, String>>(), recorderWrites)

        // The key observer fired (the worker applies it): what was seen is stale, the revival writes again.
        AutoBlocker.applyKeyChange(context)
        assertEquals(AdbdRevival.ENABLE_WIRELESS_DEBUGGING, AdbShell.reviveAdbdIfStopped(context, "after the key changed"))
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
    }

    @Test
    fun `a paired off that has expired lets the revival write again without any observer`() {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply { packageName = AutoBlocker.PACKAGE })
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        RecorderConnection.onBinderReceived(recorder)
        val old = System.currentTimeMillis() - AutoBlockerPolicy.INFER_HOLD_MS - 5_000
        AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true, nowMs = old)
        AutoBlocker.noteSwitchEvent(isUsb = false, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true, nowMs = old + 10)
        assertEquals(AdbdRevival.ENABLE_WIRELESS_DEBUGGING, AdbShell.reviveAdbdIfStopped(context, "expired"))
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
    }

    @Test
    fun `without the package the same undone switch-on is never called Auto Blocker`() {
        RecorderConnection.onBinderReceived(recorder)
        AutoBlockerFault.set(context, null)
        AdbShell.reviveAdbdIfStopped(context, "first")
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        assertFalse(AutoBlocker.isBlocking(context))
    }

    @Test
    fun `a key that clears lets the revival write again`() {
        RecorderConnection.onBinderReceived(recorder)
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertEquals(AdbdRevival.NOTHING, AdbShell.reviveAdbdIfStopped(context, "blocked"))
        AutoBlockerFault.set(context, AutoBlockerFault.OFF)
        assertEquals(AdbdRevival.ENABLE_WIRELESS_DEBUGGING, AdbShell.reviveAdbdIfStopped(context, "cleared"))
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
    }
}
