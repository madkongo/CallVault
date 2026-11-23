/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/**
 * BabApps #407 through the real write sites (AdbShell, UsbDebuggingRestorer, KeepPaired, the Settings row, the shutdown
 * hook): the debug fault makes the app's own `Settings.Global.put*` throw what Android 17 QPR3 Beta 3+ throws; the live
 * recorder is a mock that answers the new binder call. Nothing here replaces a decision under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class A17WriteBlockWiringTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cr get() = context.contentResolver
    private lateinit var recorder: IRecorderService
    private val recorderWrites = mutableListOf<Pair<String, String>>()
    private var recorderAnswer = "ok"

    @Before
    fun setUp() {
        context.getSharedPreferences("cv_adb_write_block", Context.MODE_PRIVATE).edit().clear().commit()
        AdbSettingsFault.set(context, true)
        AdbSettingsWriter.firstBlockableSdk = 30 // this Robolectric phone is API 35: treat it as one that can be blocked
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
        shadowOf(context as android.app.Application).grantPermissions(
            android.Manifest.permission.WRITE_SECURE_SETTINGS, android.Manifest.permission.POST_NOTIFICATIONS,
        )
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        Settings.Global.putInt(cr, "adb_enabled", 1)
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setWirelessDebuggingEnabledByUs(false)
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(false)
        recorderWrites.clear()
        recorderAnswer = "ok"
        recorder = mockk(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.setDebuggingSetting(any(), any()) } answers { recorderWrites += firstArg<String>() to secondArg<String>(); recorderAnswer }
        RecorderConnection.forceClear("test setup")
        onWifi()
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear("test teardown")
        AdbSettingsFault.set(context, false)
        AdbSettingsWriter.firstBlockableSdk = 37
        AdbSettingsWriter.appShellRoute = { _, _, _ -> false }
    }

    private fun onWifi() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = Shadow.newInstanceOf(NetworkCapabilities::class.java)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    private fun recorderUp() { RecorderConnection.onBinderReceived(recorder) }

    private fun wd() = Settings.Global.getInt(cr, "adb_wifi_enabled", -1)

    private fun notification(id: Int) =
        shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(id)

    private fun events() = UsbDebuggingEvents.readForReport(context).orEmpty()

    private fun markBlocked() { PrefsAppWriteLatch(context).markBlocked("test") }

    private fun duringACall() = shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_OFFHOOK)

    // ---- switching on (AdbShell.enableWirelessDebugging) ----

    @Test
    fun `switching on goes through the live recorder and the app's own write is never reached`() {
        recorderUp()
        assertTrue(AdbShell.enableWirelessDebugging(context))
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
        assertTrue(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
        assertEquals(AppWriteState.UNKNOWN, AdbSettingsWriter.appWriteState(context))
    }

    @Test
    fun `switching on with no recorder meets the refusal, learns it, changes nothing and asks the user once`() {
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertEquals(0, wd())
        assertFalse(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
        assertEquals(AppWriteState.BLOCKED, AdbSettingsWriter.appWriteState(context))
        assertNotNull("the tap-to-open notification", notification(4739))
        assertTrue(events(), events().contains("refuses") && events().contains("MANAGE_DEBUGGING"))
    }

    @Test
    fun `switching on does not write again once the build is known to refuse`() {
        markBlocked()
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertEquals(0, wd())
        assertNotNull(notification(4739))
    }

    @Test
    fun `switching on never happens during a call, through any route`() {
        recorderUp()
        duringACall()
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertTrue(recorderWrites.isEmpty())
        assertEquals(0, wd())
    }

    @Test
    fun `a Wireless debugging switch the user turned off is still not turned on`() {
        recorderUp()
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(true)
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertTrue(recorderWrites.isEmpty())
    }

    // ---- switching off (AdbShell.releaseWirelessDebugging) ----

    private fun weTurnedItOn() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        AppPreferences(context).setWirelessDebuggingEnabledByUs(true)
    }

    @Test
    fun `on a build that works, the release goes through the recorder`() {
        weTurnedItOn()
        PrefsAppWriteLatch(context).markWorks()
        recorderUp()
        AdbShell.releaseWirelessDebugging(context, "test")
        assertEquals(listOf("adb_wifi_enabled" to "0"), recorderWrites)
        assertFalse(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
    }

    @Test
    fun `on a build known to refuse, a switch we turned on is kept on and the user is told once`() {
        weTurnedItOn()
        markBlocked()
        recorderUp()
        AdbShell.releaseWirelessDebugging(context, "test")
        assertTrue("the recorder could write, but nothing could switch it back on later", recorderWrites.isEmpty())
        assertEquals(1, wd())
        assertTrue(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
        assertEquals(WirelessDebuggingRelease.KEEP_CANNOT_RESTORE, AdbShell.releaseDecision(context))
        assertNotNull(notification(4738))
        assertTrue(events(), events().contains("KEEP_CANNOT_RESTORE"))
    }

    @Test
    fun `on an unknown build the release learns first with its own write, so a refusal changes nothing`() {
        weTurnedItOn()
        recorderUp()
        AdbShell.releaseWirelessDebugging(context, "test")
        assertTrue("the recorder must not switch it off before we know it could be switched back on", recorderWrites.isEmpty())
        assertEquals(1, wd())
        assertEquals(AppWriteState.BLOCKED, AdbSettingsWriter.appWriteState(context))
        assertNotNull(notification(4738))
    }

    @Test
    fun `on an unknown build whose own write works the release is done by that write and the build is known`() {
        AdbSettingsFault.set(context, false)
        weTurnedItOn()
        recorderUp()
        AdbShell.releaseWirelessDebugging(context, "test")
        assertEquals(0, wd())
        assertTrue(recorderWrites.isEmpty())
        assertEquals(AppWriteState.WORKS, AdbSettingsWriter.appWriteState(context))
    }

    @Test
    fun `a switch the user turned on is never switched off, on any build`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        PrefsAppWriteLatch(context).markWorks()
        recorderUp()
        AdbShell.releaseWirelessDebugging(context, "test")
        assertTrue(recorderWrites.isEmpty())
        assertEquals(1, wd())
    }

    @Test
    fun `no release during a call`() {
        weTurnedItOn()
        PrefsAppWriteLatch(context).markWorks()
        recorderUp()
        duringACall()
        AdbShell.releaseWirelessDebugging(context, "test")
        assertTrue(recorderWrites.isEmpty())
        assertEquals(1, wd())
    }

    // ---- the revival cycle's off half ----

    @Test
    fun `the cycle does not start on a build known to refuse`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        markBlocked()
        val off = AdbShell.cycleOffWrite(context)
        assertFalse(off.text, off.proceed)
        assertEquals(1, wd())
    }

    @Test
    fun `the cycle learns with its own write on an unknown build and stops at a refusal`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val off = AdbShell.cycleOffWrite(context)
        assertFalse(off.text, off.proceed)
        assertEquals(1, wd())
        assertEquals(AppWriteState.BLOCKED, AdbSettingsWriter.appWriteState(context))
        assertNotNull(notification(4739))
    }

    @Test
    fun `the cycle goes on when the app's own write works, and never uses a shell that would die with adbd`() {
        AdbSettingsFault.set(context, false)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        recorderUp()
        val off = AdbShell.cycleOffWrite(context)
        assertTrue(off.text, off.proceed)
        assertEquals(0, wd())
        assertTrue(recorderWrites.isEmpty())
    }

    // ---- USB debugging: the restorer and the Settings row ----

    @Test
    fun `the USB-debugging restorer writes through the recorder`() {
        recorderUp()
        UsbDebuggingRestorer.turnOn(context, why = "test")
        assertEquals(listOf("adb_enabled" to "1"), recorderWrites)
    }

    @Test
    fun `the Settings row's USB-debugging switch writes through the recorder and reports the truth`() {
        recorderUp()
        assertTrue(AdbSettingsWriter.writeUsbDebugging(context, turnOn = false))
        assertEquals(listOf("adb_enabled" to "0"), recorderWrites)

        recorderAnswer = "failed: exit 1: nope"
        assertFalse(AdbSettingsWriter.writeUsbDebugging(context, turnOn = true))
    }

    @Test
    fun `the Settings row cannot switch USB debugging during a call`() {
        recorderUp()
        duringACall()
        assertFalse(AdbSettingsWriter.writeUsbDebugging(context, turnOn = false))
        assertTrue(recorderWrites.isEmpty())
    }

    @Test
    fun `the Settings row reports a refusal as not written when nothing can write`() {
        assertFalse(AdbSettingsWriter.writeUsbDebugging(context, turnOn = true))
        assertEquals(1, Settings.Global.getInt(cr, "adb_enabled", -1))
    }

    // ---- "Stay paired" ----

    @Test
    fun `the pairing time limit is written through the recorder`() {
        recorderUp()
        assertTrue(KeepPaired.systemLimit(context).write(0L))
        assertEquals(listOf("adb_allowed_connection_time" to "0"), recorderWrites)
    }

    @Test
    fun `the pairing time limit write reports a refusal instead of throwing`() {
        assertFalse(KeepPaired.systemLimit(context).write(0L))
    }

    // ---- the shutdown hook ----

    private fun shutdownReads(wdValue: String) {
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } returns wdValue
    }

    @Test
    fun `at shutdown the live recorder switches Wireless debugging on and what happened is recorded`() {
        recorderUp(); shutdownReads("0")
        PrefsAppWriteLatch(context).markBlocked("test")
        Settings.Global.putInt(cr, "boot_count", 5)
        assertEquals(ShutdownWdDecision.SWITCH_ON, ShutdownWdHook.run(context))
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
        assertTrue(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
        assertTrue(events(), events().contains("shutdown") && events().contains("SWITCH_ON"))
    }

    @Test
    fun `at shutdown a switch the user turned off is left off`() {
        recorderUp(); shutdownReads("0")
        AppPreferences(context).setWirelessDebuggingTurnedOffByUser(true)
        assertEquals(ShutdownWdDecision.LEAVE_USERS_OFF, ShutdownWdHook.run(context))
        assertTrue(recorderWrites.isEmpty())
    }

    @Test
    fun `at shutdown a switch that is already on is left alone and not claimed as ours`() {
        recorderUp(); shutdownReads("1")
        assertEquals(ShutdownWdDecision.LEAVE_ALREADY_ON, ShutdownWdHook.run(context))
        assertTrue(recorderWrites.isEmpty())
        assertFalse(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
    }

    @Test
    fun `at shutdown nothing is written in Shizuku mode or with recording switched off`() {
        recorderUp(); shutdownReads("0")
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        assertEquals(ShutdownWdDecision.SKIP_MODE, ShutdownWdHook.run(context))
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        AppPreferences(context).setRecordingState(RecordingState.STOPPED)
        assertEquals(ShutdownWdDecision.SKIP_RECORDING_OFF, ShutdownWdHook.run(context))
        assertTrue(recorderWrites.isEmpty())
    }

    @Test
    fun `at shutdown during a call nothing is written`() {
        recorderUp(); shutdownReads("0")
        duringACall()
        assertEquals(ShutdownWdDecision.SKIP_CALL, ShutdownWdHook.run(context))
        assertTrue(recorderWrites.isEmpty())
    }

    @Test
    fun `at shutdown with no recorder there is nothing to ask`() {
        assertEquals(ShutdownWdDecision.SKIP_NO_RECORDER, ShutdownWdHook.run(context))
        assertEquals(0, wd())
    }

    @Test
    fun `the registered receiver hears the system shutdown broadcast and runs the hook`() {
        recorderUp(); shutdownReads("0")
        val receiver = ShutdownWdReceiver()
        context.registerReceiver(receiver, ShutdownWdReceiver.filter())
        context.sendBroadcast(Intent(Intent.ACTION_SHUTDOWN))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
        context.unregisterReceiver(receiver)
    }

    @Test
    fun `after the next boot the phone's answer is logged once`() {
        recorderUp(); shutdownReads("0")
        Settings.Global.putInt(cr, "boot_count", 5)
        ShutdownWdHook.run(context)
        assertNull(ShutdownWdHook.reportAfterBoot(context, readWd = { 1 })) // same boot: nothing to say yet
        Settings.Global.putInt(cr, "boot_count", 6)
        val line = ShutdownWdHook.reportAfterBoot(context, readWd = { 0 })
        assertNotNull(line)
        assertTrue(events(), events().contains("after the reboot") && events().contains("now=0"))
        assertNull("only once", ShutdownWdHook.reportAfterBoot(context, readWd = { 0 }))
    }

    @Test
    fun `the user-visible notification is cleared when the recorder is back`() {
        AdbShell.enableWirelessDebugging(context) // posts it
        assertNotNull(notification(4739))
        com.baba.callvault.system.health.SilentFailureNotifier.clearWirelessDebuggingSwitchOnRequest(context)
        assertNull(notification(4739))
    }
}
