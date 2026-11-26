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
import com.baba.callvault.server.WdWatchRecord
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
        daemon = null
        WdDaemonRecords.override = WdDaemonRecords.Source { daemon }
    }

    @After
    fun tearDown() { ShutdownWindow.close(app); WdDaemonRecords.override = null }

    /** What the stand-in recorder (or its copy) holds; null = nothing can be read. */
    private var daemon: WdDaemonRecords.Fetched? = null

    private fun rec(
        seq: Long, boot: Int, kind: WdWatchRecord.Kind, value: Int, minutesAgo: Long = 0, focus: String = "na", adbmgr: String = "na",
        ours: Boolean = false, appAlive: Boolean = false, shutdown: Boolean = false,
    ) = WdWatchRecord(seq, boot, kind, value, System.currentTimeMillis() - minutesAgo * 60_000L, 0L, focus, adbmgr, ours, appAlive, shutdown)

    private fun holds(vararg r: WdWatchRecord, viaFile: Boolean = false) { daemon = WdDaemonRecords.Fetched(r.toList(), r.maxOf { it.seq }, viaFile) }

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
        holds(rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 40), rec(2, 6, WdWatchRecord.Kind.START, 0))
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
    fun `no record and the last sign of life long before the reboot is a real gap, asked about`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        holds(rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 30), rec(2, 6, WdWatchRecord.Kind.START, 0))
        reboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
        assertTrue(events(), events().contains("ASKED_GAP"))
    }

    @Test
    fun `no record and no recorder record of the earlier boot at all is a gap, asked about`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        holds(rec(1, 6, WdWatchRecord.Kind.START, 0))
        reboot()
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
        assertTrue(events(), events().contains("ASKED_GAP"))
    }

    @Test
    fun `no record, a fresh recorder record, but one that says off, is asked about`() {
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        holds(rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 0, minutesAgo = 1), rec(2, 6, WdWatchRecord.Kind.START, 0))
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

    // ---- the PRODUCTION order, through the recorder's records (BabApps #454): a watch running, the app killed, the phone or the process restarts, the baseline ----

    private fun appWasWatching() {
        WirelessDebuggingReading.onWatchersRegistered(app)                    // the app's watch was registered and running
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")          // the ledger saw it on
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20))         // the recorder started watching
        WdDaemonRecords.consume(app)                                           // the app's cursor is at the recorder's START
        // the app is killed: no stop, no shutdown broadcast, no record
    }

    private fun newProcessBaseline(boot: Int = 5, wd: Int = 0) {
        Settings.Global.putInt(cr, "boot_count", boot)
        Settings.Global.putInt(cr, "adb_wifi_enabled", wd)
        WdLedger.forgetForTest() // a new process: the ledger is read from storage
        val service = Robolectric.buildService(DaemonKeepAliveService::class.java).get()
        DaemonKeepAliveService::class.java.getDeclaredMethod("baselineWirelessDebugging").apply { isAccessible = true }.invoke(service)
    }

    private fun settingsFocus() = WdWatchRecord.focusPackage(RecorderWdEvidence.settingsPackages(app).firstOrNull() ?: "com.android.settings")

    @Test
    fun `the app is killed, the user turns it off at Settings, the recorder records it, the app restarts, it is the user's and nothing is written`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "shade"))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.WANTS_OFF, WdLedger.of(app).wish)
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `the app is killed, Wi-Fi drops, Android logs its line, the recorder records it, the app restarts, it is Android's and nothing is asked`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "asleep", adbmgr = "net"))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.NONE, WdLedger.of(app).wish)
        assertEquals(WdActor.ANDROID, WdLedger.of(app).lastChange?.by)
    }

    @Test
    fun `Android's line and the user at Settings in one record is asked about, never settled as Android's`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "shade", adbmgr = "net"))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `an off with neither the user nor Android's line in the record is asked about`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "asleep", adbmgr = "none"))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `the app is killed and the recorder is dead too, nothing can be read, the off is asked about`() {
        appWasWatching()
        daemon = null
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `an older recorder, which answers nothing, is a gap that is asked about`() {
        appWasWatching()
        daemon = null // an older recorder answers null or empty, and has no copy
        newProcessBaseline()
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `the recorder restarted inside the gap, its START record is a coverage break and the off is asked about`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.START, 0, minutesAgo = 4), rec(3, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 3, focus = "shade"))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `a stale copy of the records, with no recorder up, is a coverage break and the off is asked about`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 90), rec(2, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 60), viaFile = true)
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `a change made while the app was alive was seen live and is not replayed`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "shade", appAlive = true))
        WdDaemonRecords.consume(app).let { assertTrue(it.unseenChanges.isEmpty()) }
    }

    @Test
    fun `the recorder's own write is never asked about`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "na", ours = true))
        newProcessBaseline()
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
        assertEquals(WdActor.OURS, WdLedger.of(app).lastChange?.by)
    }

    @Test
    fun `our own write found in the app's own log is never asked about, even when the recorder did not flag it`() {
        appWasWatching()
        val at = System.currentTimeMillis() - 5 * 60_000L
        WdOwnWriteLog.note(app, 0, wallMs = at + 2_000L)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "na", ours = false))
        newProcessBaseline()
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
    }

    @Test
    fun `an on by the recorder's record that is not ours and has no third-party facts never ends a question`() {
        appWasWatching()
        WdLedger.of(app).setWish(UserWdWish.ASKING, "asked")
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 1, minutesAgo = 5, focus = "na"))
        newProcessBaseline(wd = 1)
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `our own release whose off the dead app never recorded is not asked about even when nothing covers the gap`() {
        appWasWatching()
        WdOwnWriteLog.note(app, 0)
        daemon = null
        newProcessBaseline()
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
    }

    @Test
    fun `a process restart with the switch still on and the recorder covering it asks nothing`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 2))
        newProcessBaseline(wd = 1)
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
    }

    // ---- the reboot branch: the recorder's records outlive the reboot ----

    @Test
    fun `a crash reboot with the recorder's last record before it saying on and fresh, is Android's boot reset and nothing is asked`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 60), rec(2, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 3), rec(3, 6, WdWatchRecord.Kind.START, 0))
        newProcessBaseline(boot = 6)
        assertTrue(events(), events().contains("BOOT_RESET_DAEMON_RECORD"))
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
    }

    @Test
    fun `a crash reboot with a stale last record is asked about`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 90), rec(2, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 40), rec(3, 6, WdWatchRecord.Kind.START, 0))
        newProcessBaseline(boot = 6)
        assertTrue(events(), events().contains("ASKED_GAP"))
        assertEquals(UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `a shutdown-time off is never the last record before the reboot`() {
        appWasWatching()
        holds(
            rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 3), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 1, shutdown = true),
            rec(3, 6, WdWatchRecord.Kind.START, 0),
        )
        newProcessBaseline(boot = 6)
        assertTrue(events(), events().contains("BOOT_RESET_DAEMON_RECORD"))
    }

    @Test
    fun `a user off on record stops the reboot branch, as it does for the shutdown record`() {
        appWasWatching()
        AppPreferences(app).setWirelessDebuggingTurnedOffByUser(true)
        holds(rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 2), rec(2, 6, WdWatchRecord.Kind.START, 0))
        newProcessBaseline(boot = 6)
        assertFalse(events(), events().contains("BOOT_RESET_DAEMON_RECORD"))
        assertTrue(events(), events().contains("ASKED_GAP"))
    }

    @Test
    fun `a change seen this boot before the first look stops the reboot branch`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 2), rec(2, 6, WdWatchRecord.Kind.START, 0))
        // The production order: the watch registers, the observer then hears an unexplained off, and the first look follows (the pieces of the baseline, with the change between).
        Settings.Global.putInt(cr, "boot_count", 6)
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        WdLedger.forgetForTest()
        WirelessDebuggingReading.onWatchersRegistered(app)
        WirelessDebuggingReading.recordOff(app, nonUser = false)
        ShutdownWdHook.firstLookAfterBoot(app, WdState.OFF)
        assertFalse(events(), events().contains("BOOT_RESET_DAEMON_RECORD"))
        assertTrue(events(), events().contains("ASKED_GAP"))
    }

    @Test
    fun `a crash reboot when no recorder record can be read yet waits, it neither writes nor asks`() {
        appWasWatching()
        daemon = null
        newProcessBaseline(boot = 6)
        assertTrue(events(), events().contains("WAITING"))
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }
}
