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
import org.robolectric.Shadows.shadowOf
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
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        daemon = null
        WdDaemonRecords.override = WdDaemonRecords.Source { _, _, _ -> daemon }
    }

    @After
    fun tearDown() { ShutdownWindow.close(app); WdDaemonRecords.override = null }

    /** What the stand-in recorder (or its copy) holds; null = nothing can be read. */
    private var daemon: WdDaemonRecords.Fetched? = null

    /** The elapsed clock at the moment the ledger saw the switch on (appWasWatching): a record "N minutes ago" is (20 - N) minutes AFTER it, as in the real order of events. */
    private var anchorElapsed = 0L

    private fun rec(
        seq: Long, boot: Int, kind: WdWatchRecord.Kind, value: Int, minutesAgo: Long = 0, focus: String = "na", adbmgr: String = "na",
        ours: Boolean = false, appAlive: Boolean = false, shutdown: Boolean = false,
    ) = WdWatchRecord(
        seq, boot, kind, value, System.currentTimeMillis() - minutesAgo * 60_000L, anchorElapsed + (20 - minutesAgo).coerceAtLeast(0) * 60_000L + 1_000L,
        focus, adbmgr, ours, appAlive, shutdown,
    )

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
        anchorElapsed = android.os.SystemClock.elapsedRealtime()
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20))         // the recorder started watching
        WdDaemonRecords.consume(app, 1).also { WdDaemonRecords.commit(app, it) } // the app's cursor is at the recorder's START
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
    fun `a change made inside the app's own watch interval was seen live and is not replayed`() {
        appWasWatching()
        // The app's watch ran from 10 minutes ago until now (its marks), so a change 5 minutes ago was seen live.
        WdWatchIntervals.start(app, System.currentTimeMillis() - 10 * 60_000L); WdWatchIntervals.mark(app, System.currentTimeMillis())
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "shade"))
        WdDaemonRecords.consume(app, 0).let { assertEquals(WdDaemonRecords.Coverage.COVERED, it.coverage); assertTrue(it.unseenChanges.isEmpty()) }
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
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 60), rec(2, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 1), rec(3, 6, WdWatchRecord.Kind.START, 0))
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
            rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 1), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 0, shutdown = true),
            rec(3, 6, WdWatchRecord.Kind.START, 0),
        )
        newProcessBaseline(boot = 6)
        assertTrue(events(), events().contains("BOOT_RESET_DAEMON_RECORD"))
    }

    @Test
    fun `a user off on record stops the reboot branch, as it does for the shutdown record`() {
        appWasWatching()
        AppPreferences(app).setWirelessDebuggingTurnedOffByUser(true)
        holds(rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 1), rec(2, 6, WdWatchRecord.Kind.START, 0))
        newProcessBaseline(boot = 6)
        assertFalse(events(), events().contains("BOOT_RESET_DAEMON_RECORD"))
        assertTrue(events(), events().contains("ASKED_GAP"))
    }

    @Test
    fun `a change seen this boot before the first look stops the reboot branch`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 1), rec(2, 6, WdWatchRecord.Kind.START, 0))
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

    // ---- round 7: gaps, sentinels, agreement, intervals, the hold, and the answer path ----

    @Test
    fun `the last recorded value ON and the value now OFF, with no START, is a break and is asked about`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 1))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `a crash five minutes after the last ON record, with a fifteen minute heartbeat, is asked about`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 60), rec(2, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 5), rec(3, 6, WdWatchRecord.Kind.START, 0))
        newProcessBaseline(boot = 6)
        assertTrue(events(), events().contains("ASKED_GAP"))
        assertFalse(events(), events().contains("BOOT_RESET_DAEMON_RECORD"))
    }

    @Test
    fun `a missing sequence number in the stretch is a gap and is asked about`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(3, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 4, focus = "shade"))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `records that start long after the cursor, the range between rotated away, are a gap and are asked about`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(50, 5, WdWatchRecord.Kind.HEARTBEAT, 0, minutesAgo = 4), rec(51, 5, WdWatchRecord.Kind.HEARTBEAT, 0, minutesAgo = 1))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `an unparseable line in the copy is a break and is asked about`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        daemon = WdDaemonRecords.Fetched(
            listOf(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(3, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 4, focus = "shade")), 3, viaFile = true, unparseable = 1,
        )
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `a page that could not be completed is a break and is asked about, never covered`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        daemon = WdDaemonRecords.Fetched(listOf(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 4, focus = "shade")), 2, viaFile = false, truncated = true)
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `the answer ends before the recorder's newest record is a break`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        daemon = WdDaemonRecords.Fetched(listOf(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 4, focus = "shade")), 9, viaFile = false)
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `no new record returned while the recorder holds newer ones is a break`() {
        appWasWatching()
        // The value now equals the last returned record, so only the sequence check can say that newer records exist.
        daemon = WdDaemonRecords.Fetched(listOf(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20)), 7, viaFile = false)
        assertEquals(WdDaemonRecords.Coverage.BREAK, WdDaemonRecords.consume(app, 1).coverage)
    }

    @Test
    fun `a record with no valid value is a break, it is never replayed as an off`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        // The sentinel sits in the middle: the last recorded value (0) equals the value now, so only the validity check can catch it.
        holds(
            rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, -1, minutesAgo = 6, focus = "shade"),
            rec(3, 5, WdWatchRecord.Kind.HEARTBEAT, 0, minutesAgo = 1),
        )
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
        assertTrue(WdDaemonRecords.consume(app, 0).coverage == WdDaemonRecords.Coverage.BREAK)
    }

    @Test
    fun `a BREAK record in the stretch is a break and is asked about`() {
        appWasWatching()
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.BREAK, 1, minutesAgo = 6), rec(3, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 4, focus = "shade"))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
    }

    @Test
    fun `no cursor and this boot's START rotated out of the ring is unknown, never counted as covered from sequence zero`() {
        WirelessDebuggingReading.onWatchersRegistered(app) // no earlier consume: no cursor
        holds(rec(50, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 4), rec(51, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 1))
        assertEquals(WdDaemonRecords.Coverage.UNKNOWN, WdDaemonRecords.consume(app, 1).coverage)
    }

    @Test
    fun `the cursor moves only after the replay is committed, a death in between replays the change again`() {
        appWasWatching()
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 4, focus = "shade"))
        val first = WdDaemonRecords.consume(app, 0)
        assertEquals(1, first.unseenChanges.size)
        val again = WdDaemonRecords.consume(app, 0) // the process died before commit
        assertEquals("replayed again, never lost", 1, again.unseenChanges.size)
        WdDaemonRecords.commit(app, again)
        assertEquals(0, WdDaemonRecords.consume(app, 0).unseenChanges.size)
    }

    @Test
    fun `a change in a stretch where the app's process lived but its watch was stopped is replayed`() {
        appWasWatching()
        WdWatchIntervals.end(app, System.currentTimeMillis() - 12 * 60_000L) // the watch stopped 12 minutes ago, the process lived on
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20), rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "shade", appAlive = true))
        newProcessBaseline()
        assertEquals(events(), UserWdWish.WANTS_OFF, WdLedger.of(app).wish)
    }

    @Test
    fun `an interval that never got an end mark is closed at its last mark, never left open`() {
        val now = System.currentTimeMillis()
        WdWatchIntervals.start(app, now - 60 * 60_000L); WdWatchIntervals.mark(app, now - 50 * 60_000L)
        WdWatchIntervals.start(app, now - 5 * 60_000L)
        assertTrue(WdWatchIntervals.watchedAt(app, now - 55 * 60_000L))
        assertFalse("after the last mark of the dead watch and before the next start", WdWatchIntervals.watchedAt(app, now - 30 * 60_000L))
        assertTrue(WdWatchIntervals.watchedAt(app, now - 5 * 60_000L)) // the open one, at its start
    }

    @Test
    fun `waiting is a hold the enable gate respects on a phone whose switch read is not redacted`() {
        appWasWatching()
        daemon = null
        newProcessBaseline(boot = 6)
        assertTrue(WdWaiting.isWaiting(app))
        assertFalse("not redacted: the app's own read is the truth", WirelessDebuggingReading.mayBeRedacted(app))
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        assertFalse("the switch is not written on while waiting", AdbShell.enableWirelessDebugging(app))
        assertEquals(0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `waiting ends in the next boot, a stale flag holds nothing`() {
        appWasWatching()
        daemon = null
        newProcessBaseline(boot = 6)
        assertTrue(WdWaiting.isWaiting(app))
        Settings.Global.putInt(cr, "boot_count", 7)
        assertFalse(WdWaiting.isWaiting(app))
    }

    @Test
    fun `waiting ends when the records can decide`() {
        appWasWatching()
        daemon = null
        newProcessBaseline(boot = 6)
        holds(rec(1, 5, WdWatchRecord.Kind.HEARTBEAT, 1, minutesAgo = 1), rec(2, 6, WdWatchRecord.Kind.START, 0))
        ShutdownWdHook.retryWaiting(app, WdState.OFF) // the keep-alive tick
        assertFalse(WdWaiting.isWaiting(app))
        assertTrue(events(), events().contains("BOOT_RESET_DAEMON_RECORD"))
    }

    @Test
    fun `the user's answer turn it back on works with no recorder up, the app writes the switch itself`() {
        WdLedger.of(app).setWish(UserWdWish.ASKING, "asked")
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        val on = AdbShell.asUserRequest { AdbShell.enableWirelessDebugging(app) }
        assertTrue(on)
        assertEquals(1, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    // ---- round 8 ----

    @Test
    fun `an off handled live, then the user answers turn it back on, then the process is killed, the replay leaves WANTS_ON`() {
        appWasWatching()
        // Live: the off at +15 min is attributed and asked about; at +16 min the user answers "turn it back on" (the wish is WANTS_ON, the write may have failed).
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(15))
        WdLedger.of(app).recordChange(0, WdActor.UNKNOWN, "off, seen live")
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(1))
        WdLedger.of(app).setWish(UserWdWish.WANTS_ON, "the user answered: turn it on")
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        // The recorder's poll stamped the same off 3 s after it happened; the app's watch interval ended at its last mark before it (nothing marks it as seen).
        holds(
            rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20),
            rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "shade").copy(elapsed = anchorElapsed + 15 * 60_000L + 3_000L),
        )
        newProcessBaseline()
        assertEquals(events(), UserWdWish.WANTS_ON, WdLedger.of(app).wish)
    }

    @Test
    fun `an off the app saw live is not applied a second time by the replay`() {
        appWasWatching()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(15))
        WdLedger.of(app).recordChange(0, WdActor.USER, "off, seen live")
        val liveAt = WdLedger.of(app).lastChange!!.atElapsed
        WdLedger.of(app).setWish(UserWdWish.WANTS_OFF, "the user switched it off")
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(3))
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(
            rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20),
            rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "shade").copy(elapsed = liveAt + 3_000L),
        )
        newProcessBaseline()
        assertEquals("the live change stands, nothing was recorded over it", liveAt, WdLedger.of(app).lastChange!!.atElapsed)
        assertEquals(UserWdWish.WANTS_OFF, WdLedger.of(app).wish)
    }

    @Test
    fun `a record older than the last wish change never moves the wish, even when the live change left no trace`() {
        appWasWatching()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(16))
        WdLedger.of(app).setWish(UserWdWish.WANTS_ON, "the user answered: turn it on") // the live handler never recorded the off
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(
            rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20),
            rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "shade").copy(elapsed = anchorElapsed + 15 * 60_000L),
        )
        newProcessBaseline()
        assertEquals(events(), UserWdWish.WANTS_ON, WdLedger.of(app).wish)
    }

    @Test
    fun `an off newer than the user's answer is still replayed`() {
        appWasWatching()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(10))
        WdLedger.of(app).setWish(UserWdWish.WANTS_ON, "the user answered: turn it on")
        Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
        holds(
            rec(1, 5, WdWatchRecord.Kind.START, 1, minutesAgo = 20),
            rec(2, 5, WdWatchRecord.Kind.CHANGE, 0, minutesAgo = 5, focus = "shade").copy(elapsed = anchorElapsed + 15 * 60_000L),
        )
        newProcessBaseline()
        assertEquals(events(), UserWdWish.WANTS_OFF, WdLedger.of(app).wish)
    }

    @Test
    fun `the wish's change time survives a process restart`() {
        appWasWatching()
        WdLedger.of(app).setWish(UserWdWish.WANTS_ON, "answer")
        val at = WdLedger.of(app).wishChangedAt()
        WdLedger.forgetForTest()
        assertEquals(at, WdLedger.of(app).wishChangedAt())
    }

    @Test
    fun `waiting with nothing readable for the bound becomes a question, the user is told, never held silently`() {
        appWasWatching()
        daemon = null
        newProcessBaseline(boot = 6)
        assertTrue(WdWaiting.isWaiting(app))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(WdWaiting.BOUND_MS - 10_000L))
        ShutdownWdHook.retryWaiting(app, WdState.OFF)
        assertTrue("still waiting just inside the bound", WdWaiting.isWaiting(app))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(20))
        ShutdownWdHook.retryWaiting(app, WdState.OFF)
        assertFalse(WdWaiting.isWaiting(app))
        assertEquals(events(), UserWdWish.ASKING, WdLedger.of(app).wish)
        assertTrue(events(), events().contains("ASKED_UNREADABLE"))
        assertEquals("nothing was written", 0, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }

    @Test
    fun `after the bound the user's answer turn it back on works with no recorder`() {
        appWasWatching()
        daemon = null
        newProcessBaseline(boot = 6)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(WdWaiting.BOUND_MS + 1_000L))
        ShutdownWdHook.retryWaiting(app, WdState.OFF)
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        shadowOf(app).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        assertTrue(AdbShell.asUserRequest { AdbShell.enableWirelessDebugging(app) })
        assertEquals(1, Settings.Global.getInt(cr, "adb_wifi_enabled"))
    }
}
