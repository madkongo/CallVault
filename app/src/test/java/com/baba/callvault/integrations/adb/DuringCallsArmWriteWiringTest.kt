/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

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
import com.baba.callvault.testing.SharedStateReset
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
 * G04-E (BabApps #124), the emulator's call-loss bug: in "only during calls" a ring asks for Wireless debugging on, and the writer refused it
 * ("a call is in progress"), so the recorder never launched. The arm write must pass the call veto; nothing else may.
 * Through the real writer ([AdbShell.enableWirelessDebugging] and [AdbSettingsWriter.write]) with a RINGING phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuringCallsArmWriteWiringTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver

    @Before fun setUp() {
        SharedStateReset.resetAll()
        context.getSharedPreferences("cv_adb_write_block", Context.MODE_PRIVATE).edit().clear().commit()
        AutoBlocker.forgetLogStateForTest()
        BoundedCall.forgetForTest()
        AdbShell.forgetFirstOwnOnWriteForTest()
        AdbSettingsWriter.forgetLogThinningForTest()
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(false)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        // The network's identity (a BSSID), so the trust store can say "this network allowed it".
        val info = Shadow.newInstanceOf(android.net.wifi.WifiInfo::class.java)
        org.robolectric.util.ReflectionHelpers.setField(info, "mBSSID", "aa:bb:cc:dd:ee:ff")
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(caps).setTransportInfo(info)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        ring()
    }

    @After fun tearDown() {
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        SharedStateReset.resetAll()
    }

    private fun ring() = shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_RINGING)

    private fun chooseModeAndTrustNetwork() {
        WirelessDebuggingModeStore.apply(AppPreferences(context), WirelessDebuggingMode.DURING_CALLS)
        DuringCallsTrustStore(context).markTrusted(DuringCallsTrustStore.hashOfCurrent(context))
    }

    private fun log() = UsbDebuggingEvents.readForReport(context).orEmpty()

    @Test fun `a ring with the mode on, a trusted network and the switch off arms, the write passes the call veto`() {
        chooseModeAndTrustNetwork()
        DuringCallsWd.onCallSignal()
        assertTrue("the arm is refused today: ${log()}", AdbShell.enableWirelessDebugging(context))
        assertEquals(1, Settings.Global.getInt(cr, "adb_wifi_enabled"))
        assertTrue(log(), log().contains("setting write during a call: allowed"))
    }

    @Test fun `the same write with no ring or dial signal is not lifted`() {
        chooseModeAndTrustNetwork()
        // No signal: the gate itself says the mode keeps it off, and nothing is written.
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test fun `a switch-on with the mode off during a call stays refused`() {
        // The mode is not chosen: an ordinary writer, a ringing phone, and a stale arm window from an earlier use of the mode.
        DuringCallsWd.onCallSignal()
        AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "1").let {
            assertEquals(WriteOutcome.REFUSED_CALL, it.outcome)
        }
        assertFalse(AdbShell.enableWirelessDebugging(context) && Settings.Global.getInt(cr, "adb_wifi_enabled") == 1)
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test fun `a switch-off during a call stays refused, even with the mode on and the window open`() {
        chooseModeAndTrustNetwork()
        DuringCallsWd.onCallSignal()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val off = AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "0", WritePlan.APP_ONLY)
        assertEquals(WriteOutcome.REFUSED_CALL, off.outcome)
        assertEquals(1, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test fun `a USB-debugging write during a call stays refused even in the arm window`() {
        chooseModeAndTrustNetwork()
        DuringCallsWd.onCallSignal()
        val usb = AdbSettingsWriter.write(context, AdbSettingsWriter.USB, "1", WritePlan.APP_ONLY)
        assertEquals(WriteOutcome.REFUSED_CALL, usb.outcome)
    }

    @Test fun `the lift is not left behind, a plain write on the same thread after the arm is refused again`() {
        chooseModeAndTrustNetwork()
        DuringCallsWd.onCallSignal()
        assertTrue(AdbShell.enableWirelessDebugging(context))
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        assertEquals(WriteOutcome.REFUSED_CALL, AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "1").outcome)
    }
}
