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
        AdbSettingsWriter.forgetLogThinningForTest()
        BoundedCall.forgetForTest()
        AdbShell.forgetFirstOwnOnWriteForTest()
        com.baba.callvault.integrations.adb.WdLedger.current().resetForNewBoot() // marks are process-wide: an earlier test's write must not look recent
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
        // The shell's own reads: the truth, where the app's own read is redacted by the debug fault.
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { Settings.Global.getInt(cr, "adb_wifi_enabled", 0).toString() }
        every { recorder.diagnosticDump("setting_adb_enabled", any()) } answers { Settings.Global.getInt(cr, "adb_enabled", 0).toString() }
        every { recorder.setDebuggingSetting(any(), any()) } answers { recorderWrites += firstArg<String>() to secondArg<String>(); recorderAnswer }
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        WirelessDebuggingReading.recordOff(context, nonUser = true) // most tests: an off that is Android's or ours
        onWifi()
        shadowOf(context.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_IDLE)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        AdbSettingsFault.set(context, false)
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

    private fun title(id: Int) = notification(id)?.extras?.getString(android.app.Notification.EXTRA_TITLE)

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
        Settings.Global.putInt(cr, "adb_enabled", 0) // it is off: only then is there something to write (BabApps #411)
        UsbDebuggingRestorer.turnOn(context, why = "test")
        assertEquals(listOf("adb_enabled" to "1"), recorderWrites)
    }

    @Test
    fun `the Settings row's USB-debugging switch writes through the recorder and reports the truth`() {
        recorderUp()
        assertTrue(AdbSettingsWriter.writeUsbDebugging(context, turnOn = false).written)
        assertEquals(listOf("adb_enabled" to "0"), recorderWrites)

        recorderAnswer = "failed: exit 1: nope"
        Settings.Global.putInt(cr, "adb_enabled", 1)
        assertFalse(AdbSettingsWriter.writeUsbDebugging(context, turnOn = false).written)
    }

    @Test
    fun `the Settings row cannot switch USB debugging during a call`() {
        recorderUp()
        duringACall()
        val r = AdbSettingsWriter.writeUsbDebugging(context, turnOn = false)
        assertEquals(WriteOutcome.REFUSED_CALL, r.outcome)
        assertTrue(recorderWrites.isEmpty())
    }

    @Test
    fun `the Settings row reports a refusal as not written when nothing can write`() {
        assertFalse(AdbSettingsWriter.writeUsbDebugging(context, turnOn = true).written)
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
        WirelessDebuggingReading.recordOff(context, nonUser = true) // seen in this boot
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
        WirelessDebuggingReading.onWatchersRegistered(context) // the record is kept until the watch has started (BabApps #408)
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

    // ---- review round: the read, the proof, the readback ----

    @Test
    fun `the debug fault also redacts the app's own read of Wireless debugging, as QPR3 does`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        assertFalse(AdbShell.isWirelessDebuggingEnabled(context))
        AdbSettingsFault.set(context, false)
        assertTrue(AdbShell.isWirelessDebuggingEnabled(context))
    }

    @Test
    fun `the state is read through the shell where the app's read is redacted, and unknown without a recorder`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        assertEquals(WdState.UNKNOWN, WirelessDebuggingReading.state(context))
        recorderUp()
        assertEquals(WdState.ON, WirelessDebuggingReading.state(context))
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        assertEquals(WdState.OFF, WirelessDebuggingReading.state(context))
    }

    @Test
    fun `an automatic switch-on is not made when nothing proves the off was not the user's`() {
        recorderUp()
        WirelessDebuggingReading.recordOff(context, nonUser = false)
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertTrue(recorderWrites.isEmpty())
    }

    @Test
    fun `a switch-on the user asked for does not need the proof`() {
        recorderUp()
        WirelessDebuggingReading.recordOff(context, nonUser = false)
        assertTrue(AdbShell.asUserRequest { AdbShell.enableWirelessDebugging(context) })
        assertEquals(listOf("adb_wifi_enabled" to "1"), recorderWrites)
    }

    @Test
    fun `a switch the shell reads as on is not written again and not claimed as ours`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        recorderUp()
        assertTrue(AdbShell.enableWirelessDebugging(context))
        assertTrue(recorderWrites.isEmpty())
        assertFalse(AppPreferences(context).wasWirelessDebuggingEnabledByUs())
    }

    @Test
    fun `at shutdown an off nobody has accounted for is left alone`() {
        recorderUp(); shutdownReads("0")
        WirelessDebuggingReading.recordOff(context, nonUser = false)
        assertEquals(ShutdownWdDecision.SKIP_USER_STATE_UNPROVEN, ShutdownWdHook.run(context))
        assertTrue(recorderWrites.isEmpty())
    }

    @Test
    fun `at shutdown nothing is done on a phone where the app can write by itself`() {
        recorderUp(); shutdownReads("0")
        PrefsAppWriteLatch(context).markWorks()
        assertEquals(ShutdownWdDecision.SKIP_APP_CAN_WRITE, ShutdownWdHook.run(context))
        assertTrue(recorderWrites.isEmpty())
    }

    @Test
    fun `the release with no recorder and a redacted read still runs the learning write`() {
        weTurnedItOn()
        AdbShell.releaseWirelessDebugging(context, "test")
        assertEquals(AppWriteState.BLOCKED, AdbSettingsWriter.appWriteState(context))
        assertEquals(1, wd())
    }

    @Test
    fun `a recorder that answered failed but whose shell read shows the setting changed is a success`() {
        recorderUp()
        // The write happens, the reply is lost: what the shell then sees is that it did change.
        every { recorder.setDebuggingSetting(any(), any()) } answers { Settings.Global.putInt(cr, "adb_enabled", 0); "failed: exit 1: reply lost" }
        assertTrue(AdbSettingsWriter.writeUsbDebugging(context, turnOn = false).written)
    }

    @Test
    fun `an ambiguous answer is read back before failure is reported, and a real failure is still one`() {
        recorderUp()
        recorderAnswer = "failed: exit 1: nope"
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        assertFalse(AdbSettingsWriter.write(context, "adb_wifi_enabled", "1").written)
    }

    @Test
    fun `the ask for a blocked switch-on says turn it on only when the shell read says it is off`() {
        recorderUp()
        recorderAnswer = "failed: exit 1: nope"
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertEquals(context.getString(com.baba.callvault.R.string.notif_wd_needed_title), title(4739))
    }

    @Test
    fun `with no way to read the switch the ask says check it, not turn it on`() {
        assertFalse(AdbShell.enableWirelessDebugging(context))
        assertEquals(context.getString(com.baba.callvault.R.string.notif_wd_check_title), title(4739))
    }

    @Test
    fun `when the shell reads it as on, a failed write asks nothing`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        recorderUp()
        recorderAnswer = "failed: exit 1: nope"
        // already on: the gate answers ALREADY_ON before any write
        assertTrue(AdbShell.enableWirelessDebugging(context))
        assertNull(notification(4739))
    }

    @Test
    fun `the cycle that cannot run asks for an off and on again, not a turn on`() {
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        markBlocked()
        AdbShell.cycleOffWrite(context)
        assertEquals(context.getString(com.baba.callvault.R.string.notif_wd_cycle_title), title(4739))
    }

    @Test
    fun `a refusal repeated at every attempt is written to the always-on log once`() {
        markBlocked()
        repeat(4) { AdbShell.enableWirelessDebugging(context) }
        val lines = events().lines().count { it.contains("setting write adb_wifi_enabled=1") && it.contains("BLOCKED") }
        assertEquals(events(), 1, lines)
    }

    // ---- review round 3 ----

    private fun setBoot(n: Int) { Settings.Global.putInt(cr, "boot_count", n) }

    @Test
    fun `the proof of a non-user off belongs to the boot it was seen in`() {
        setBoot(5)
        WirelessDebuggingReading.recordOff(context, nonUser = true)
        assertTrue(WirelessDebuggingReading.userStateProven(context))
        setBoot(6)
        assertFalse(WirelessDebuggingReading.userStateProven(context))
    }

    @Test
    fun `starting and stopping the watchers drops the proof, and a start that follows no stop is a logged gap`() {
        WirelessDebuggingReading.recordOff(context, nonUser = true)
        assertFalse(WirelessDebuggingReading.onWatchersRegistered(context)) // first start: no earlier watch
        assertFalse("registration starts with no proof", WirelessDebuggingReading.userStateProven(context))
        WirelessDebuggingReading.recordOff(context, nonUser = true)
        WirelessDebuggingReading.onWatchersUnregistered(context)
        assertFalse(WirelessDebuggingReading.userStateProven(context))
        assertFalse(WirelessDebuggingReading.onWatchersRegistered(context))
        // the process died while watching: no stop was ever seen
        assertTrue(WirelessDebuggingReading.onWatchersRegistered(context))
    }

    @Test
    fun `a change nobody could read is our own off when we wrote it a moment ago, and unexplained otherwise`() {
        WirelessDebuggingReading.recordOff(context, nonUser = false)
        WirelessDebuggingReading.onUnreadableChange(context)
        assertFalse(WirelessDebuggingReading.userStateProven(context))
        AdbShell.markOwnWirelessDebuggingWrite(0)
        WirelessDebuggingReading.onUnreadableChange(context)
        assertTrue(WirelessDebuggingReading.userStateProven(context))
    }

    @Test
    fun `the revival cycle with a dead recorder puts the switch back on after its own off`() {
        // A redacting build (learnt), the app can write, nothing alive to read or write for us.
        AdbSettingsFault.set(context, false)
        WirelessDebuggingReading.markRedacted(context)
        WirelessDebuggingReading.recordOff(context, nonUser = false)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        val cycle = AdbShell.runWdCycle(context, offWaitMs = 0)
        assertTrue(cycle.offText, cycle.proceed)
        assertTrue("the on half must not be refused as the user's off", cycle.enabledOk)
        assertEquals(1, wd())
    }

    @Test
    fun `a build is learnt as redacting when the shell reads on and the app does not, and then needs the proof`() {
        AdbSettingsFault.set(context, false)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        recorderUp()
        // a truthful build: nothing to prove, and the app's own read is trusted without asking the shell
        assertFalse(WirelessDebuggingReading.mayBeRedacted(context))
        assertTrue(WirelessDebuggingReading.userStateProven(context))
        // the app's read says off while the shell says on: redacted
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } returns "1"
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        WirelessDebuggingReading.learnRedaction(context)
        assertTrue(WirelessDebuggingReading.isRedactedBuild(context))
        assertTrue(WirelessDebuggingReading.mayBeRedacted(context))
        WirelessDebuggingReading.recordOff(context, nonUser = false)
        assertFalse(WirelessDebuggingReading.userStateProven(context))
    }

    @Test
    fun `a truthful build is never learnt as redacting from agreeing reads`() {
        AdbSettingsFault.set(context, false)
        recorderUp()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        WirelessDebuggingReading.learnRedaction(context)
        assertFalse(WirelessDebuggingReading.isRedactedBuild(context))
    }

    @Test
    fun `on a build with a truthful read the app's own off is believed without asking the shell`() {
        AdbSettingsFault.set(context, false)
        recorderUp()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        assertEquals(WdState.OFF, WirelessDebuggingReading.state(context))
        io.mockk.verify(exactly = 0) { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) }
    }

    @Test
    fun `a read that got no answer is no information, not unknown`() {
        recorderUp()
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } throws android.os.DeadObjectException()
        assertEquals(WdState.NO_INFO, WirelessDebuggingReading.state(context))
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        assertEquals(WdState.UNKNOWN, WirelessDebuggingReading.state(context))
    }

    @Test
    fun `no information is retried before anyone calls it unknown`() {
        recorderUp()
        var asks = 0
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers {
            if (++asks < 3) throw android.os.DeadObjectException() else "1"
        }
        assertEquals(WdState.ON, WirelessDebuggingReading.stateWithRetry(context, attempts = 3, pauseMs = 10))
        asks = -100
        assertEquals(WdState.NO_INFO, WirelessDebuggingReading.stateWithRetry(context, attempts = 2, pauseMs = 10))
    }

    @Test
    fun `two reads at once both get the shell's answer`() {
        recorderUp()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { Thread.sleep(300); "1" }
        val results = java.util.concurrent.CopyOnWriteArrayList<WdState>()
        val threads = (1..2).map { Thread { results += WirelessDebuggingReading.state(context) }.apply { start() } }
        threads.forEach { it.join(10_000) }
        assertEquals(listOf(WdState.ON, WdState.ON), results.toList())
    }

    @Test
    fun `two writes at once both reach the recorder and neither falls through to a refusal`() {
        recorderUp()
        Settings.Global.putInt(cr, "adb_enabled", 0) // both are off, so both writes are needed
        every { recorder.setDebuggingSetting(any(), any()) } answers {
            Thread.sleep(300); recorderWrites += firstArg<String>() to secondArg<String>(); "ok"
        }
        val results = java.util.concurrent.CopyOnWriteArrayList<WriteOutcome>()
        val threads = listOf("adb_wifi_enabled" to "1", "adb_enabled" to "1").map { (k, v) ->
            Thread { results += AdbSettingsWriter.write(context, k, v).outcome }.apply { start() }
        }
        threads.forEach { it.join(20_000) }
        assertEquals(listOf(WriteOutcome.WRITTEN, WriteOutcome.WRITTEN), results.toList())
        assertEquals(2, recorderWrites.size)
    }

    @Test
    fun `when the recorder dies with the write and nothing can read it back the answer says it is not known`() {
        recorderUp()
        every { recorder.setDebuggingSetting(any(), any()) } throws android.os.DeadObjectException()
        every { recorder.diagnosticDump(any(), any()) } throws android.os.DeadObjectException()
        val r = AdbSettingsWriter.writeUsbDebugging(context, turnOn = false)
        assertFalse(r.written)
        assertTrue("an unclear answer is not a plain failure", r.ambiguous)
    }

    @Test
    fun `a plain refusal is not ambiguous`() {
        assertFalse(AdbSettingsWriter.writeUsbDebugging(context, turnOn = false).ambiguous)
    }

    @Test
    fun `at shutdown a refused write does not leave a mark that the switch-on was ours`() {
        recorderUp(); shutdownReads("0")
        recorderAnswer = "failed: exit 1: nope"
        ShutdownWdHook.run(context)
        assertFalse(AdbShell.didWeJustSetWirelessDebugging(enabled = true))
    }

    @Test
    fun `our own off through the release is proof for the next switch-on`() {
        weTurnedItOn()
        PrefsAppWriteLatch(context).markWorks()
        recorderUp()
        WirelessDebuggingReading.recordOff(context, nonUser = false)
        AdbShell.releaseWirelessDebugging(context, "test")
        assertTrue(WirelessDebuggingReading.userStateProven(context))
    }

    // ---- review round 4 ----

    @Test
    fun `a build first seen with Wireless debugging off is learnt as redacting after our own on is answered ok`() {
        AdbSettingsFault.set(context, false)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0) // the app's read stays 0 ...
        recorderUp()
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } returns "1" // ... while the shell reads on
        assertTrue(AdbSettingsWriter.write(context, "adb_wifi_enabled", "1").written)
        assertTrue(WirelessDebuggingReading.isRedactedBuild(context))
    }

    @Test
    fun `no answer after every retry is treated as unreadable, which keeps the proof only for our own write`() {
        WirelessDebuggingReading.recordOff(context, nonUser = true)
        WirelessDebuggingReading.onChangeWithoutReading(context, WdState.NO_INFO)
        assertFalse(WirelessDebuggingReading.userStateProven(context))
        AdbShell.markOwnWirelessDebuggingWrite(0)
        WirelessDebuggingReading.onChangeWithoutReading(context, WdState.NO_INFO)
        assertTrue(WirelessDebuggingReading.userStateProven(context))
        // a real answer is not this function's business
        WirelessDebuggingReading.recordOff(context, nonUser = true)
        WirelessDebuggingReading.onChangeWithoutReading(context, WdState.OFF)
        assertTrue(WirelessDebuggingReading.userStateProven(context))
    }

    @Test
    fun `a release whose answer is ambiguous keeps the mark that the switch-off may have been ours`() {
        weTurnedItOn()
        PrefsAppWriteLatch(context).markWorks()
        recorderUp()
        every { recorder.setDebuggingSetting(any(), any()) } throws android.os.DeadObjectException()
        every { recorder.diagnosticDump(any(), any()) } throws android.os.DeadObjectException()
        AdbSettingsFault.set(context, false) // the app's own write is not the issue here; the recorder died with the write
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        // the app's own write would succeed, so make it refuse: only a refusal leaves the answer ambiguous
        AdbSettingsFault.set(context, true)
        AdbShell.disableWirelessDebugging(context)
        assertTrue(AdbShell.didWeJustSetWirelessDebugging(enabled = false))
    }

    @Test
    fun `a plain refusal still takes the mark back`() {
        weTurnedItOn()
        PrefsAppWriteLatch(context).markBlocked("test")
        AdbShell.disableWirelessDebugging(context)
        assertFalse(AdbShell.didWeJustSetWirelessDebugging(enabled = false))
    }

    @Test
    fun `A17_FORGET also forgets the learnt hidden-switch mark and its proof`() {
        WirelessDebuggingReading.markRedacted(context)
        WirelessDebuggingReading.recordOff(context, nonUser = true)
        AdbWriteBlockStoreForDebug.forget(context)
        assertFalse(WirelessDebuggingReading.isRedactedBuild(context))
        AdbSettingsFault.set(context, false)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        assertTrue("the read is trusted again, so no proof is needed", WirelessDebuggingReading.userStateProven(context))
    }

    @Test
    fun `learning that the build hides the switch is said once even when two threads learn at the same moment`() {
        AdbSettingsFault.set(context, false)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        recorderUp()
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } returns "1"
        assertTrue(WirelessDebuggingReading.markRedacted(context, "fp-x"))
        assertFalse("the second learner says nothing", WirelessDebuggingReading.markRedacted(context, "fp-x"))
        AdbWriteBlockStoreForDebug.forget(context)
        val go = java.util.concurrent.CountDownLatch(1)
        val threads = (0 until 4).map { Thread { go.await(); WirelessDebuggingReading.learnRedaction(context) } }
        threads.forEach { it.start() }; go.countDown(); threads.forEach { it.join() }
        assertEquals(1, Regex("hides Wireless debugging from the app").findAll(events()).count())
    }

    @Test
    fun `two keep decisions with different reasons are both in the always-on timeline`() {
        weTurnedItOn()
        recorderUp()
        // Call A: an unknown build, the write is refused and learnt.
        AdbShell.disableWirelessDebugging(context)
        // Call B: a later release on the now-known build.
        AdbShell.releaseWirelessDebugging(context, "keep-alive relaunch") // a reason the app really passes (a free text is shaped as text, BabApps #484 A1)
        val kept = Regex("kept ON[^\\n]*").findAll(events()).map { it.value }.toList()
        assertEquals(events(), 2, kept.size)
        assertTrue(kept[0].contains("the write was refused"))
        assertTrue(kept[1].contains("release after keep-alive relaunch"))
    }

    @Test
    fun `a shutdown whose switch-on was refused is saved as not written, and an ambiguous one as written`() {
        recorderUp()
        recorderAnswer = "failed: nope"
        ShutdownWdHook.run(context)
        assertEquals(ShutdownWdRecord.DECISION_NOT_WRITTEN, ShutdownWdRecord.load(context)?.decision)
        ShutdownWdRecord.clear(context)
        AdbSettingsWriter.forgetLogThinningForTest()
        BoundedCall.forgetForTest()
        var reads = 0
        every { recorder.diagnosticDump("setting_adb_wifi_enabled", any()) } answers { if (reads++ == 0) "0" else throw android.os.DeadObjectException() }
        every { recorder.setDebuggingSetting(any(), any()) } throws android.os.DeadObjectException()
        ShutdownWdHook.run(context)
        assertEquals("SWITCH_ON", ShutdownWdRecord.load(context)?.decision)
    }

    @Test
    fun `the report after a reboot carries a note when CallVault switched it on before the report`() {
        AdbShell.forgetFirstOwnOnWriteForTest()
        ShutdownWdRecord.save(context, ShutdownWdRecord(bootCount = 1, atMs = 1_000L, before = 1, decision = "LEAVE_ALREADY_ON", after = null))
        val untouched = ShutdownWdHook.reportAfterBoot(context, readWd = { 1 })!!.render()
        assertTrue(untouched, !untouched.contains("CallVault tried to switch it on at") && untouched.contains("no write"))
        ShutdownWdRecord.save(context, ShutdownWdRecord(bootCount = 1, atMs = 1_000L, before = 1, decision = "LEAVE_ALREADY_ON", after = null))
        AdbShell.markOwnWirelessDebuggingWrite(1) // the keep-alive's first enable after boot
        val touched = ShutdownWdHook.reportAfterBoot(context, readWd = { 1 })!!.render()
        assertTrue(touched, touched.contains("CallVault tried to switch it on at"))
        AdbShell.forgetFirstOwnOnWriteForTest()
    }

    @Test
    fun `a switch-on a button asked for (Pair in setup) is consent to manage it, not a wish to keep it on`() {
        recorderUp()
        WirelessDebuggingReading.recordOff(context, nonUser = false)
        assertTrue(AdbShell.asUserRequest { AdbShell.enableWirelessDebugging(context) })
        assertEquals("a new user who finishes setup", UserWdWish.NONE, WdLedger.of(context).wish)
        assertEquals(WdActor.OURS, WdLedger.of(context).onOwner)
        assertEquals(WirelessDebuggingRelease.SWITCH_OFF, AdbShell.releaseDecision(context, WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD))
    }

    @Test
    fun `only an explicit answer or the user's own on is a wish to keep it on, and WHEN_NEEDED never releases that`() {
        recorderUp()
        AdbShell.asUserRequest { AdbShell.enableWirelessDebugging(context) }
        WdLedger.of(context).setWish(UserWdWish.WANTS_ON, "the user answered: turn it on")
        assertEquals(WirelessDebuggingRelease.LEAVE_USERS_SWITCH, AdbShell.releaseDecision(context, WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD))
    }

    @Test
    fun `an automatic switch-on is not the user's wish and is released as before`() {
        recorderUp()
        assertTrue(AdbShell.enableWirelessDebugging(context))
        assertEquals(UserWdWish.NONE, WdLedger.of(context).wish)
        assertEquals(WirelessDebuggingRelease.SWITCH_OFF, AdbShell.releaseDecision(context, WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD))
    }

    @Test
    fun `a switch-on borrowed for the loopback listener is not the user's wish even when a button asked for it`() {
        recorderUp()
        AppPreferences(context).setOfflineRecordingEnabled(true) // offline recording on, USB debugging on, no listener armed: the switch is borrowed
        WirelessDebuggingReading.recordOff(context, nonUser = true)
        assertTrue(AdbShell.asUserRequest { AdbShell.enableWirelessDebugging(context) })
        assertTrue(events(), events().contains("borrowed for the loopback listener"))
        assertEquals("it goes straight back off, so it is not held on", UserWdWish.NONE, WdLedger.of(context).wish)
        assertEquals(WirelessDebuggingRelease.SWITCH_OFF, AdbShell.releaseDecision(context, WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD))
    }
}
