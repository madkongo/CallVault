package com.baba.callvault.integrations.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.RecorderConnection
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

/**
 * BabApps #419: with debug logging OFF (AppLogger writes nothing) every enable / release decision of Wireless debugging and
 * its reason must still reach the always-on timeline, once per change, never twice in a row. Runs the real
 * AdbShell.enableWirelessDebugging / releaseWirelessDebugging / disableWirelessDebugging; the only fakes are the phone's
 * settings, Wi-Fi and the recorder route.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdDecisionTimelineTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver

    @Before
    fun setUp() {
        context.filesDir.listFiles()?.filter { it.name.startsWith("usb_debugging_events") }?.forEach { it.delete() }
        AdbShell.forgetDecisionLogForTest()
        AdbSettingsWriter.forgetLogThinningForTest()
        AdbShell.forgetFirstOwnOnWriteForTest()
        com.baba.callvault.integrations.adb.WdLedger.current().resetForNewBoot()
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
        AdbSettingsFault.set(context, false)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        Settings.Global.putInt(cr, "adb_enabled", 0)
        val prefs = AppPreferences(context)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setWirelessDebuggingEnabledByUs(false)
        prefs.setWirelessDebuggingTurnedOffByUser(false)
        WirelessDebuggingReading.recordOff(context, nonUser = true)
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
        wifi(true)
    }

    @After
    fun tearDown() {
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
    }

    private fun wifi(connected: Boolean) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        // Every network the phone knows, so none of them still reads as Wi-Fi when it is meant to be off.
        for (network in cm.allNetworks.toList() + cm.activeNetwork) {
            val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
            shadowOf(caps).addTransportType(if (connected) NetworkCapabilities.TRANSPORT_WIFI else NetworkCapabilities.TRANSPORT_CELLULAR)
            shadowOf(cm).setNetworkCapabilities(network, caps)
        }
    }

    private fun timeline() = UsbDebuggingEvents.readForReport(context).orEmpty()
    private fun count(needle: String) = timeline().lines().count { it.contains(needle) }

    @Test
    fun `no Wi-Fi refusal is in the timeline with its reason and inputs`() {
        wifi(false)
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertTrue(timeline(), timeline().contains("enable decision NO_WIFI"))
        assertTrue(timeline(), timeline().contains("wifi=NOT_CONNECTED"))
    }

    @Test
    fun `respecting the user's off is in the timeline`() {
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(true)
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertTrue(timeline(), timeline().contains("enable decision RESPECT_USER"))
        assertTrue(timeline(), timeline().contains("userTurnedOff=true"))
    }

    @Test
    fun `a missing grant is in the timeline`() {
        shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertTrue(timeline(), timeline().contains("enable decision NO_GRANT"))
    }

    @Test
    fun `already on is in the timeline`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        assertTrue(AdbShell.enableWirelessDebugging(context))
        assertTrue(timeline(), timeline().contains("enable decision ALREADY_ON"))
    }

    @Test
    fun `a switch-free path that may not enable says so`() {
        AdbShell.withoutEnablingWirelessDebugging { assertFalse(AdbShell.enableWirelessDebugging(context)) }
        assertTrue(timeline(), timeline().contains("enable decision NOT_ALLOWED"))
    }

    @Test
    fun `a successful switch-on says WRITE and that it worked`() {
        assertTrue(AdbShell.enableWirelessDebugging(context))
        assertTrue(timeline(), timeline().contains("enable decision WRITE"))
        assertTrue(timeline(), timeline().contains("write ok=true"))
    }

    @Test
    fun `the same refusal repeated every tick is one line, a changed reason is a new line`() {
        wifi(false)
        repeat(5) { AdbShell.enableWirelessDebugging(context) }
        assertEquals(timeline(), 1, count("enable decision NO_WIFI"))
        wifi(true)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(true)
        AdbShell.enableWirelessDebugging(context)
        assertEquals(1, count("enable decision RESPECT_USER"))
        wifi(false)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(false)
        AdbShell.enableWirelessDebugging(context)
        assertEquals("back to a decision seen before is still a change", 2, count("enable decision NO_WIFI"))
    }

    @Test
    fun `the lines carry no network name or serial`() {
        wifi(false)
        AdbShell.enableWirelessDebugging(context)
        val t = timeline()
        assertFalse(t, Regex("(?i)ssid|bssid|serial").containsMatchIn(t.substringAfter("enable decision")))
    }

    // ---- release ----

    private fun weTurnedItOn() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AppPreferences(context).setWirelessDebuggingEnabledByUs(true)
    }

    @Test
    fun `a user's switch left on after a release is in the timeline with the reason`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        // A reason the app really passes (a free text would be shaped as text, BabApps #484 A1): "the permissions screen".
        AdbShell.releaseWirelessDebugging(context, "the permissions screen")
        assertTrue(timeline(), timeline().contains("release decision LEAVE_USERS_SWITCH"))
        assertTrue(timeline(), timeline().contains("the permissions screen"))
    }

    @Test
    fun `never turn off is in the timeline`() {
        weTurnedItOn()
        AppPreferences(context).setWirelessDebuggingNeverTurnOff(true)
        AdbShell.releaseWirelessDebugging(context, "r")
        assertTrue(timeline(), timeline().contains("release decision LEAVE_SETTING_ON"))
    }

    @Test
    fun `USB debugging keeping adbd up lets the release switch off and says the plan`() {
        weTurnedItOn()
        Settings.Global.putInt(cr, "adb_enabled", 1)
        AdbShell.releaseWirelessDebugging(context, "r")
        assertTrue(timeline(), timeline().contains("release decision SWITCH_OFF"))
        assertTrue(timeline(), timeline().contains("DROP_USB_KEEPS_ADBD"))
    }

    @Test
    fun `a release that finds it already off says so`() {
        AdbShell.releaseWirelessDebugging(context, "r")
        assertTrue(timeline(), timeline().contains("release decision ALREADY_OFF"))
    }

    @Test
    fun `repeated identical releases are one line`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        repeat(4) { AdbShell.releaseWirelessDebugging(context, "r$it") }
        assertEquals(timeline(), 1, count("release decision LEAVE_USERS_SWITCH"))
    }

    @Test
    fun `a disable with no grant is in the timeline`() {
        weTurnedItOn()
        shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        assertFalse(AdbShell.disableWirelessDebugging(context))
        assertTrue(timeline(), timeline().contains("disable decision NO_GRANT"))
    }

    @Test
    fun `a Wi-Fi approval that is not allowed to switch on says why in the timeline`() {
        AppPreferences(context).setWifiNetworkAutoApproveEnabled(true)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(true)
        assertFalse(AdbShell.approveCurrentNetworkIfWanted(context))
        assertTrue(timeline(), timeline().contains("Wi-Fi approval: Wireless debugging not switched on (RESPECT_USER)"))
    }

    @Test
    fun `a Wi-Fi approval that switches it on writes its decision line before the write`() {
        AppPreferences(context).setWifiNetworkAutoApproveEnabled(true)
        AdbShell.approveCurrentNetworkIfWanted(context) // the recorder route is absent here: the write itself fails, the decision is still on record
        assertTrue(timeline(), timeline().contains("Wi-Fi approval: switching Wireless debugging on"))
        assertTrue(timeline(), timeline().contains("gate=WRITE"))
    }
}
