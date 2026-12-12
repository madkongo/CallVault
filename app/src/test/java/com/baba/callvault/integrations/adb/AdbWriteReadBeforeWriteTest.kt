/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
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

/**
 * BabApps #411 (field KB G11) through the real writer and the real call sites: a write of the value `adb_enabled` /
 * `adb_wifi_enabled` already holds is never made (on Samsung it restarts adbd), whichever route would have made it, while a
 * value nothing can read never suppresses a write the user asked for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdbWriteReadBeforeWriteTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver
    private lateinit var recorder: IRecorderService
    private val recorderWrites = mutableListOf<Pair<String, String>>()
    private val shellWrites = mutableListOf<Pair<String, String>>()
    private var shellReads: Map<String, String> = emptyMap()

    @Before
    fun setUp() {
        context.getSharedPreferences("cv_adb_write_block", Context.MODE_PRIVATE).edit().clear().commit()
        AdbSettingsFault.set(context, false)
        BoundedCall.forgetForTest()
        AdbSettingsWriter.forgetLogThinningForTest()
        AdbSettingsWriter.appShellRoute = { _, k, v -> shellWrites += k to v; true }
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
        recorderWrites.clear(); shellWrites.clear(); shellReads = emptyMap()
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_adb_enabled", any()) } answers { shellReads["adb_enabled"] }
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { shellReads["adb_wifi_enabled"] }
        every { recorder.setDebuggingSetting(any(), any()) } answers { recorderWrites += firstArg<String>() to secondArg<String>(); "ok" }
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(context, false)
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
    }

    private fun recorderUp() = RecorderConnection.onBinderReceived(recorder)

    @Test
    fun `USB debugging already on is not written, though the app's read of 0 is untrustworthy and the shell says 1`() {
        Settings.Global.putInt(cr, "adb_enabled", 0) // redacted: the app reads 0 whatever the truth
        shellReads = mapOf("adb_enabled" to "1")
        recorderUp()
        val r = AdbSettingsWriter.write(context, AdbSettingsWriter.USB, "1")
        assertEquals(WriteOutcome.ALREADY_SET, r.outcome)
        assertTrue(recorderWrites.isEmpty() && shellWrites.isEmpty())
        assertEquals("the app's own put was not made either", 0, Settings.Global.getInt(cr, "adb_enabled", -1))
    }

    @Test
    fun `an app read of 1 is the truth and needs no recorder to skip the write`() {
        Settings.Global.putInt(cr, "adb_enabled", 1)
        assertEquals(WriteOutcome.ALREADY_SET, AdbSettingsWriter.write(context, AdbSettingsWriter.USB, "1").outcome)
        assertTrue(shellWrites.isEmpty())
    }

    @Test
    fun `the Settings row's USB write over an already-on switch is not a failure and writes nothing`() {
        Settings.Global.putInt(cr, "adb_enabled", 1)
        val r = AdbSettingsWriter.writeUsbDebugging(context, turnOn = true)
        assertTrue(r.alreadySet)
        assertFalse(r.written)
        assertTrue(recorderWrites.isEmpty())
    }

    @Test
    fun `an off that is needed is written, and so is a value nothing can read`() {
        Settings.Global.putInt(cr, "adb_enabled", 0) // the app's 0 is not trusted for USB, and there is no recorder
        recorderWrites.clear()
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false } // no connection: the app's own put is the last route
        val unreadable = AdbSettingsWriter.write(context, AdbSettingsWriter.USB, "1")
        assertTrue("an unreadable value does not suppress the write the user asked for", unreadable.written)
        assertEquals(1, Settings.Global.getInt(cr, "adb_enabled", -1))

        recorderUp()
        shellReads = mapOf("adb_wifi_enabled" to "0")
        val needed = AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "1")
        assertTrue(needed.written)
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
    }

    @Test
    fun `Wireless debugging already off is not written off again, but an unproven app 0 is not enough on a redacting build`() {
        recorderUp()
        shellReads = mapOf("adb_wifi_enabled" to "0")
        assertEquals(WriteOutcome.ALREADY_SET, AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "0").outcome)
        assertTrue(recorderWrites.isEmpty())
        // The shell says it is on while the app reads 0: the write of 0 is real.
        shellReads = mapOf("adb_wifi_enabled" to "1")
        assertTrue(AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "0").written)
    }

    @Test
    fun `the recorder's own already answer is not a write and claims no ownership at the real enable site`() {
        recorderUp()
        shellReads = mapOf("adb_wifi_enabled" to "0")
        every { recorder.setDebuggingSetting(any(), any()) } returns "already: adb_wifi_enabled is already 1; nothing written"
        val r = AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "1")
        assertEquals(WriteOutcome.ALREADY_SET, r.outcome)
        assertFalse(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
    }

    @Test
    fun `the shutdown hook finding it already on writes nothing and says no write`() {
        recorderUp()
        shellReads = mapOf("adb_wifi_enabled" to "1")
        assertEquals(ShutdownWdDecision.LEAVE_ALREADY_ON, ShutdownWdHook.run(context))
        assertTrue(recorderWrites.isEmpty())
    }

    private fun onWifi() {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadow.api.Shadow.newInstanceOf(android.net.NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    @Test
    fun `enableWirelessDebugging over a switch that is already on is a success, drops its mark and claims nothing`() {
        onWifi()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        AppPreferences(context).setWirelessDebuggingEnabledByUs(false)
        com.baba.callvault.integrations.adb.WdLedger.current().resetForNewBoot()
        recorderUp()
        shellReads = mapOf("adb_wifi_enabled" to "0")
        // The switch came on between the gate's look and the write: the recorder finds it already on.
        every { recorder.setDebuggingSetting(any(), any()) } returns "already: adb_wifi_enabled is already 1; nothing written"
        assertTrue("already on is a success for the caller", AdbShell.enableWirelessDebugging(context))
        assertFalse("no mark left behind: a user off arriving next must not look like ours", AdbShell.didWeJustSetWirelessDebugging(enabled = true))
        assertFalse(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
    }

    @Test
    fun `the revival cycle's on half over a switch that is already on succeeds without claiming it`() {
        onWifi()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AppPreferences(context).setWirelessDebuggingEnabledByUs(false)
        com.baba.callvault.integrations.adb.WdLedger.current().resetForNewBoot()
        recorderUp()
        shellReads = mapOf("adb_wifi_enabled" to "0")
        every { recorder.setDebuggingSetting(any(), any()) } returns "already: adb_wifi_enabled is already 1; nothing written"
        val cycle = AdbShell.runWdCycle(context, offWaitMs = 0)
        assertTrue(cycle.proceed)
        assertTrue("the on half did not fail", cycle.enabledOk)
        assertFalse(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
        assertFalse(AdbShell.didWeJustSetWirelessDebugging(enabled = true))
    }
}
