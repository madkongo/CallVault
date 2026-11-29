/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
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

/** The probes behind the Auto Blocker verdict, on real Settings and a real PackageManager (Robolectric). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoBlockerTest {
    /** Any one symptom line: the tests are about when the verdict changes, not about the words. */
    private val WHY = SafeLine.of(AdbLines.AB_SYMPTOM_SHIZUKU_GONE)

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences(AutoBlockerStore.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        AutoBlocker.forgetLogStateForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() {
        AutoBlockerFault.set(context, null)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    private fun installRampart() {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply { packageName = AutoBlocker.PACKAGE })
    }

    private fun events() = UsbDebuggingEvents.readForReport(context).orEmpty()

    @Test fun `a phone with no Auto Blocker says nothing and does not block`() {
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        assertFalse(AutoBlocker.isBlocking(context))
    }

    @Test fun `the key reading 1 is confirmed through the real Settings read`() {
        Settings.Secure.putInt(context.contentResolver, AutoBlocker.KEY_BLOCKED_ADB, 1)
        assertEquals(AutoBlockerKeyRead.ON, AutoBlocker.readKey(context))
        assertEquals(AutoBlockerVerdict.CONFIRMED, AutoBlocker.verdict(context))
        assertTrue(events().contains("Auto Blocker: ON (the rampart_blocked_adb_cmd key reads 1)"))
    }

    @Test fun `the key reading 0 on a phone with the package is plainly off`() {
        installRampart()
        Settings.Secure.putInt(context.contentResolver, AutoBlocker.KEY_BLOCKED_ADB, 0)
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlocker.verdict(context))
    }

    @Test fun `our own symptom without the package is never called Auto Blocker`() {
        AutoBlocker.noteSymptom(context, WHY)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
    }

    @Test fun `an unreadable key with the package and a symptom is inferred, and a live recorder ends it`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        AutoBlocker.noteSymptom(context, WHY)
        assertEquals(AutoBlockerVerdict.INFERRED, AutoBlocker.verdict(context))
        assertEquals("the cache the main thread reads follows", AutoBlockerVerdict.INFERRED, AutoBlocker.cachedVerdict())
        assertTrue(events().contains("Auto Blocker symptom: Shizuku mode: the Shizuku server is gone"))
        AutoBlocker.noteRecorderAlive(context)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        assertTrue(events().contains("Auto Blocker evidence cleared"))
    }

    @Test fun `a changed key ends an inferred verdict so the next relaunch may try again`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSymptom(context, WHY)
        assertEquals(AutoBlockerVerdict.INFERRED, AutoBlocker.verdict(context))
        AutoBlocker.applyKeyChange(context)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
    }

    @Test fun `the debug fake of the key does not fake the package unless asked, so the real probe path is exercised (L2)`() {
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        assertFalse(AutoBlocker.rampartInstalled(context))
        AutoBlocker.noteSymptom(context, WHY)
        assertEquals("no package, no inference", AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        AutoBlockerFault.setFakePackage(context, true)
        assertTrue(AutoBlocker.rampartInstalled(context))
        assertEquals(AutoBlockerVerdict.INFERRED, AutoBlocker.verdict(context))
        AutoBlockerFault.setFakePackage(context, false)
    }

    @Test fun `the paired off needs both switches within the window right after our switch-on, and the package`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        assertFalse(AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true, nowMs = 1_000))
        assertTrue(AutoBlocker.noteSwitchEvent(isUsb = false, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true, nowMs = 1_030))
        assertEquals(AutoBlockerVerdict.PAIRED_OFF, AutoBlocker.verdict(context, nowMs = 2_000))
        assertTrue(AutoBlockerVerdict.PAIRED_OFF.blocking)
    }

    @Test fun `two offs far apart, or with no switch-on of ours before them, are not the pair`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true, nowMs = 1_000)
        assertFalse(AutoBlocker.noteSwitchEvent(isUsb = false, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true, nowMs = 5_000))
        AutoBlocker.forgetLogStateForTest()
        AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = false, thisReadsOff = true, otherReadsOff = true, nowMs = 9_000)
        assertFalse("the user turning both off by hand", AutoBlocker.noteSwitchEvent(isUsb = false, ownOnWriteRecent = false, thisReadsOff = true, otherReadsOff = true, nowMs = 9_020))
        assertFalse(AutoBlocker.isBlocking(context))
    }

    @Test fun `a paired off that is old enough has expired and the revival may run again`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        val now = System.currentTimeMillis()
        AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true, nowMs = now - AutoBlockerPolicy.INFER_HOLD_MS - 1_000)
        AutoBlocker.noteSwitchEvent(isUsb = false, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true, nowMs = now - AutoBlockerPolicy.INFER_HOLD_MS - 990)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context, nowMs = now))
    }

    @Test fun `an off is explained by a named verdict, a key event or a pair, and by nothing else`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        val now = System.currentTimeMillis()
        assertFalse(AutoBlocker.explainsOff(context, nowMs = now))
        AutoBlocker.noteKeyEvent(now - 2_000)
        assertTrue(AutoBlocker.explainsOff(context, nowMs = now))
        assertTrue("a real key event counts whatever USB debugging reads (stale ON or unknown) at that moment", AutoBlocker.explainsOff(context, nowMs = now))
        AutoBlocker.forgetLogStateForTest()
        assertFalse(AutoBlocker.explainsOff(context, nowMs = now))
        AutoBlocker.noteSymptom(context, WHY, now)
        assertFalse("a guess never explains an off: the user's own off stays theirs (checklist 8)", AutoBlocker.explainsOff(context, nowMs = now))
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertTrue(AutoBlocker.explainsOff(context, nowMs = now))

    }

    @Test fun `the Shizuku signal needs the package, an unreadable key, a gone server and both switches off`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.observeShizukuSignal(context, shizukuServerAnswers = true, wirelessDebuggingOff = true, usbDebuggingOff = true)
        AutoBlocker.observeShizukuSignal(context, shizukuServerAnswers = false, wirelessDebuggingOff = false, usbDebuggingOff = true)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        AutoBlocker.observeShizukuSignal(context, shizukuServerAnswers = false, wirelessDebuggingOff = true, usbDebuggingOff = true)
        assertEquals("a message only", AutoBlockerVerdict.INFERRED, AutoBlocker.verdict(context))
        assertFalse(AutoBlocker.isBlocking(context))
    }

    @Test fun `the shell read waits while a call is in progress`() {
        installRampart()
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump(any(), any()) } returns "0"
        RecorderConnection.onBinderReceived(recorder)
        shadowOf(context.getSystemService(android.telephony.TelephonyManager::class.java)).setCallState(android.telephony.TelephonyManager.CALL_STATE_OFFHOOK)
        AutoBlocker.recordShellRead(context, force = true)
        io.mockk.verify(exactly = 0) { recorder.diagnosticDump("setting_rampart_blocked_adb_cmd", any()) }
        shadowOf(context.getSystemService(android.telephony.TelephonyManager::class.java)).setCallState(android.telephony.TelephonyManager.CALL_STATE_IDLE)
    }

    @Test fun `the debug fake on and off replace only the read`() {
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertEquals(AutoBlockerVerdict.CONFIRMED, AutoBlocker.verdict(context))
        AutoBlockerFault.set(context, AutoBlockerFault.OFF)
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlocker.verdict(context))
        AutoBlockerFault.set(context, null)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
    }

    @Test fun `the report line shows the verdict, the probes and a debug fake`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        val line = AutoBlocker.reportLine(context)
        assertTrue(line, line.contains("ON (the rampart_blocked_adb_cmd key reads 1)"))
        assertTrue(line, line.contains("key=ON") && line.contains("com.samsung.android.rampart present"))
        assertTrue(line, line.contains("DEBUG FAKE 'on'"))
    }

    @Test fun `the shell read while a recorder is alive is kept for the report`() {
        installRampart()
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_rampart_blocked_adb_cmd", any()) } returns "0"
        every { recorder.diagnosticDump("setting_rampart_main_switch", any()) } returns "1"
        every { recorder.diagnosticDump("setting_rampart_auto_enabled", any()) } returns "null"
        RecorderConnection.onBinderReceived(recorder)
        AutoBlocker.recordShellRead(context, force = true)
        val line = AutoBlocker.reportLine(context)
        assertTrue(line, line.contains("blocked_adb_cmd=0 main_switch=1 turn_on_automatically=0"))
        assertTrue(events().contains("Auto Blocker as the shell reads it (recorder alive)"))
    }

    @Test fun `no recorder to ask learns nothing and writes nothing`() {
        installRampart()
        AutoBlocker.recordShellRead(context, force = true)
        assertFalse(AutoBlocker.reportLine(context).contains("last shell read"))
    }

    @Test fun `a user's own Wireless debugging off during an inferred hold is the user's, and stays off`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSymptom(context, WHY)
        assertEquals(AutoBlockerVerdict.INFERRED, AutoBlocker.verdict(context))
        val explained = AutoBlocker.explainsOff(context)
        // With the user seen at Settings it is theirs; with nothing seen it is not claimed for anyone (BabApps #434). Neither is a proof it was not theirs.
        val cause = WirelessDebuggingOffCause.of(false, false, WifiState.CONNECTED, autoBlockerOff = explained, userEvidence = true)
        assertEquals(WirelessDebuggingOffCause.USER, cause)
        assertFalse(WirelessDebuggingReading.isProofOfNonUserOff(cause))
        val unexplained = WirelessDebuggingOffCause.of(false, false, WifiState.CONNECTED, autoBlockerOff = explained)
        assertEquals(WirelessDebuggingOffCause.UNKNOWN, unexplained)
        assertFalse(WirelessDebuggingReading.isProofOfNonUserOff(unexplained))
    }

    @Test fun `our own switch-on write is a change event that reads on, and never makes a pair`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = false, nowMs = 1_000)
        assertFalse("WD reads on: that is our own write", AutoBlocker.noteSwitchEvent(isUsb = false, ownOnWriteRecent = true, thisReadsOff = false, otherReadsOff = true, nowMs = 1_010))
        assertFalse(AutoBlocker.verdict(context, nowMs = 1_100).blocking)
    }

    @Test fun `a pair needs both switches reading off at that moment`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSwitchEvent(isUsb = false, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true, nowMs = 1_000)
        assertFalse("USB still reads on", AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = true, thisReadsOff = false, otherReadsOff = true, nowMs = 1_020))
        assertFalse("the other reads on", AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = false, nowMs = 1_020))
        assertFalse(AutoBlocker.verdict(context, nowMs = 1_100).blocking)
    }

    @Test fun `a key event with USB debugging reading unknown or stale-on is Auto Blocker's off, not the user's`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteKeyEvent(System.currentTimeMillis() - 1_000)
        val cause = WirelessDebuggingOffCause.of(false, false, WifiState.CONNECTED, autoBlockerOff = AutoBlocker.explainsOff(context))
        assertEquals(WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER, cause)
    }

    // --- G04-B: the shell read is parsed, its boot kept, and the debug fake replaces only the read (design §2.3) ---

    private fun aliveRecorder(blocked: String, auto: String, main: String = "1"): IRecorderService {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_rampart_blocked_adb_cmd", any()) } returns blocked
        every { recorder.diagnosticDump("setting_rampart_auto_enabled", any()) } returns auto
        every { recorder.diagnosticDump("setting_rampart_main_switch", any()) } returns main
        RecorderConnection.onBinderReceived(recorder)
        return recorder
    }

    @Test fun `a shell read of blocked=1 while the recorder lives arms the warning, and confirms once the recorder is gone`() {
        installRampart()
        android.provider.Settings.Global.putInt(context.contentResolver, "boot_count", 4)
        aliveRecorder(blocked = "1", auto = "1")
        AutoBlocker.recordShellRead(context, force = true)
        assertEquals(1, AutoBlocker.lastShellRead(context)?.blockedAdbCmd)
        assertEquals(4, AutoBlocker.lastShellRead(context)?.bootCount)
        assertEquals(AutoBlockerVerdict.ARMED_WARN, AutoBlocker.verdict(context))
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        assertEquals(AutoBlockerVerdict.CONFIRMED, AutoBlocker.verdict(context))
        assertTrue(AutoBlocker.isBlocking(context))
    }

    @Test fun `the shell read of another boot says nothing about this one`() {
        installRampart()
        android.provider.Settings.Global.putInt(context.contentResolver, "boot_count", 4)
        aliveRecorder(blocked = "1", auto = "0")
        AutoBlocker.recordShellRead(context, force = true)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        android.provider.Settings.Global.putInt(context.contentResolver, "boot_count", 5)
        // The key is absent here and the package present: the plain key rule answers, as if no shell read existed.
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlocker.verdict(context))
        assertFalse(AutoBlocker.isBlocking(context))
    }

    @Test fun `a key change forgets the shell read, so the next relaunch may try again`() {
        installRampart()
        android.provider.Settings.Global.putInt(context.contentResolver, "boot_count", 4)
        aliveRecorder(blocked = "1", auto = "0")
        AutoBlocker.recordShellRead(context, force = true)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        assertTrue(AutoBlocker.isBlocking(context))
        AutoBlocker.applyKeyChange(context)
        assertFalse(AutoBlocker.isBlocking(context))
    }

    @Test fun `the debug fake replaces the shell read too, so the OP9 run exercises the real verdict`() {
        installRampart()
        android.provider.Settings.Global.putInt(context.contentResolver, "boot_count", 4)
        val recorder = aliveRecorder(blocked = "0", auto = "0")
        AutoBlockerFault.setShell(context, blocked = 0, auto = 1, main = 1)
        try {
            AutoBlocker.recordShellRead(context, force = true)
            io.mockk.verify(exactly = 0) { recorder.diagnosticDump("setting_rampart_blocked_adb_cmd", any()) }
            assertEquals(1, AutoBlocker.lastShellRead(context)?.autoEnable)
            assertEquals(AutoBlockerVerdict.ARMED_WARN, AutoBlocker.verdict(context))
            assertTrue(AutoBlocker.reportLine(context).contains("DEBUG FAKE shell read is set"))
        } finally {
            AutoBlockerFault.setShell(context, null, null, null)
        }
    }
}
