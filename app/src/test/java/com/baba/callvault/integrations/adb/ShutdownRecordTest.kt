/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.DaemonKeepAliveService
import org.robolectric.Robolectric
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
import org.robolectric.annotation.Config

/**
 * G04-A (BabApps #434, N2-033 gap 2): a phone where Wireless debugging is the only transport shuts down with no recorder to read the switch, so no
 * record was written and the first look after the reboot had nothing to compare with. The ledger's last value of that boot now stands in, and
 * an on at shutdown that reads off at the first look, with no change seen between, is Android's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShutdownRecordTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val cr get() = app.contentResolver

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_adb_write_block", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ShutdownWindow.close(app)
        AdbSettingsFault.set(app, false) // a truthful app read: the first look needs no recorder
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)
        Settings.Global.putInt(cr, "boot_count", 5)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
        RecorderConnection.forceClear("no recorder at shutdown")
    }

    @After
    fun tearDown() { ShutdownWindow.close(app) }

    private fun events() = UsbDebuggingEvents.readForReport(app).orEmpty()

    private fun shutDownThenReboot() {
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        Settings.Global.putInt(cr, "boot_count", 6)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        WirelessDebuggingReading.onWatchersRegistered(app)
    }

    @Test
    fun `with no recorder at shutdown the ledger's last value is saved as the record`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        val record = ShutdownWdRecord.load(app)
        assertNotNull("a record exists although no recorder could read the switch", record)
        assertEquals(1, record!!.before)
        assertEquals(5, record.bootCount)
    }

    @Test
    fun `on at shutdown and off at the first look after the boot, nothing seen between, is the shutdown's and not the user's`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        shutDownThenReboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertTrue(events(), events().contains("decision ANDROID_SHUTDOWN"))
        assertFalse(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
        assertTrue(WirelessDebuggingReading.userStateProven(app) || !WirelessDebuggingReading.mayBeRedacted(app))
    }

    @Test
    fun `off at the last look of the boot is no proof, the record says so`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        WdLedger.of(app).recordChange(0, WdActor.USER, "switched off")
        shutDownThenReboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertTrue(events(), events().contains("NOT_PROVEN"))
    }

    @Test
    fun `no record while the watch was not running, the ledger's value may be old`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        assertNull(ShutdownWdRecord.load(app))
    }

    @Test
    fun `no record after a change nothing could read`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        WirelessDebuggingReading.onUnreadableChange(app)
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        assertNull(ShutdownWdRecord.load(app))
    }

    @Test
    fun `no record after a gap in the watch`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        WirelessDebuggingReading.onWatchersRegistered(app) // the earlier watch never stopped: a gap
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        assertNull(ShutdownWdRecord.load(app))
    }

    @Test
    fun `no record while another mode held the switch`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        WdLedger.of(app).apply { recordChange(1, WdActor.OURS, "switched on"); markLeftBuiltIn() }
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        assertNull(ShutdownWdRecord.load(app))
    }

    @Test
    fun `a ledger that saw nothing this boot writes no record, as before`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        assertNull(ShutdownWdRecord.load(app))
    }

    @Test
    fun `a ledger value from an earlier boot is not offered`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        Settings.Global.putInt(cr, "boot_count", 6)
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        assertNull(ShutdownWdRecord.load(app))
    }

    private fun reboot() {
        Settings.Global.putInt(cr, "boot_count", 6)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        WirelessDebuggingReading.onWatchersRegistered(app)
    }

    @Test
    fun `no record, the ledger saw it on in an earlier boot, and it reads off at the first look, is asked about and nothing is written`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        reboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `no record and a switch that was never seen on is nothing to ask about`() {
        reboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
    }

    @Test
    fun `no record and a switch that reads on is nothing to ask about`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        reboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.ON)
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
    }

    @Test
    fun `on at shutdown, off after the reboot, with a change seen in between, is asked about`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        reboot()
        WirelessDebuggingReading.recordOff(app, nonUser = false) // a change the observer saw and nothing explained
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `no record but the watch was alive just before the reboot and the ledger saw it on, is Android's boot reset and nothing is asked`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        WirelessDebuggingReading.noteWatchAlive(app, wallMs = System.currentTimeMillis() - 2 * 60 * 1000L)
        reboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
        assertTrue(events(), events().contains("BOOT_RESET_HEARTBEAT"))
        assertTrue("the restore rules may switch it on again", WirelessDebuggingReading.userStateProven(app) || !WirelessDebuggingReading.mayBeRedacted(app))
    }

    @Test
    fun `no record and the last sign of life long before the reboot is a real gap, asked about`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        WirelessDebuggingReading.noteWatchAlive(app, wallMs = System.currentTimeMillis() - 30 * 60 * 1000L)
        reboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
        assertTrue(events(), events().contains("ASKED_GAP"))
    }

    @Test
    fun `no record and no sign of life at all is a gap, asked about`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        reboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
        assertTrue(events(), events().contains("ASKED_GAP"))
    }

    @Test
    fun `no record, a recent sign of life, but a value the ledger no longer vouches for, is asked about`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        WdLedger.of(app).markValueUnknown()
        WirelessDebuggingReading.noteWatchAlive(app, wallMs = System.currentTimeMillis() - 60_000L)
        reboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `the alive mark is written at most every five minutes`() {
        val t = System.currentTimeMillis()
        WirelessDebuggingReading.noteWatchAlive(app, wallMs = t)
        WirelessDebuggingReading.noteWatchAlive(app, wallMs = t + 60_000L)
        assertEquals(t, WirelessDebuggingReading.lastWatchAlive(app)?.first)
        WirelessDebuggingReading.noteWatchAlive(app, wallMs = t + WirelessDebuggingReading.ALIVE_EVERY_MS + 1)
        assertEquals(t + WirelessDebuggingReading.ALIVE_EVERY_MS + 1, WirelessDebuggingReading.lastWatchAlive(app)?.first)
    }

    // ---- the PRODUCTION order: a watch running, marks written, a crash (no shutdown record), a new process, the baseline (registration, then the first look) ----

    private fun previousProcessRunning(aliveMinutesBeforeBoot: Long?) {
        WirelessDebuggingReading.onWatchersRegistered(app)                 // the watch was registered and running
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")       // the ledger saw it on
        if (aliveMinutesBeforeBoot != null) WirelessDebuggingReading.noteWatchAlive(app, wallMs = System.currentTimeMillis() - aliveMinutesBeforeBoot * 60 * 1000L)
        // the crash: no stop, no shutdown broadcast, no record
    }

    private fun newProcessBaseline(boot: Int = 6, wd: Int = 0) {
        Settings.Global.putInt(cr, "boot_count", boot)
        Settings.Global.putInt(cr, "adb_wifi_enabled", wd)
        WdLedger.forgetForTest() // a new process: the ledger is read from storage
        val service = Robolectric.buildService(DaemonKeepAliveService::class.java).get()
        DaemonKeepAliveService::class.java.getDeclaredMethod("baselineWirelessDebugging").apply { isAccessible = true }.invoke(service)
    }

    @Test
    fun `after a crash reboot with the watch alive just before it, the real baseline calls it Android's boot reset and asks nothing`() {
        previousProcessRunning(aliveMinutesBeforeBoot = 2)
        newProcessBaseline()
        assertTrue(events(), events().contains("BOOT_RESET_HEARTBEAT"))
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
        assertTrue(WirelessDebuggingReading.userStateProven(app) || !WirelessDebuggingReading.mayBeRedacted(app))
    }

    @Test
    fun `after a crash reboot with the last mark long before it, the real baseline asks`() {
        previousProcessRunning(aliveMinutesBeforeBoot = 30)
        newProcessBaseline()
        assertTrue(events(), events().contains("ASKED_GAP"))
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `a user off on record stops the heartbeat branch, as it does for the shutdown record`() {
        previousProcessRunning(aliveMinutesBeforeBoot = 2)
        AppPreferences(app).setWirelessDebuggingTurnedOffByUser(true)
        newProcessBaseline()
        assertFalse(events(), events().contains("BOOT_RESET_HEARTBEAT"))
        assertEquals(UserWdWish.WANTS_OFF, WdLedger.of(app).wish)
    }

    @Test
    fun `a change seen this boot before the first look stops the heartbeat branch`() {
        previousProcessRunning(aliveMinutesBeforeBoot = 2)
        Settings.Global.putInt(cr, "boot_count", 6)
        WirelessDebuggingReading.recordOff(app, nonUser = false) // an unexplained off the observer saw in this boot
        newProcessBaseline()
        assertFalse(events(), events().contains("BOOT_RESET_HEARTBEAT"))
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `the process died in this boot and the switch now reads off where the ledger saw it on, it is asked about at once`() {
        previousProcessRunning(aliveMinutesBeforeBoot = 1)
        newProcessBaseline(boot = 5, wd = 0) // the same boot: no reboot, only a process restart
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
        assertTrue(events(), events().contains("after a process restart in this boot"))
    }

    @Test
    fun `a process restart in this boot with the switch still on asks nothing`() {
        previousProcessRunning(aliveMinutesBeforeBoot = 1)
        newProcessBaseline(boot = 5, wd = 1)
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
    }
}
