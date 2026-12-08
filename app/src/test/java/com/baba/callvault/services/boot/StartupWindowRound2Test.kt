/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.boot.StartupWindowPolicy.Close
import com.baba.callvault.services.boot.StartupWindowPolicy.Held
import com.baba.callvault.services.recording.DownSource
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.system.health.SilentFailureNotifier
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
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

/** BabApps #538 round 2: an unreadable saved window, the end alarm, a notice that was not posted, what ready takes down, and the process dying. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StartupWindowRound2Test {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private fun log() = StartupTestKit.log(app)
    private fun ids() = StartupTestKit.ids(app)
    private fun prefs() = app.getSharedPreferences("cv_startup_window", Context.MODE_PRIVATE)

    @Before fun setUp() = StartupTestKit.reset(app)
    @After fun tearDown() { unmockkAll(); StartupWindow.resetForTest(); StartupNotices.resetForTest() }

    private fun open() = StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)

    /** A new process: nothing in memory, the clock is the same boot's. */
    private fun newProcess() {
        StartupWindow.resetForTest()
        StartupWindow.elapsedNow = { StartupTestKit.elapsed }
        StartupWindow.wallNow = { 1_700_000_000_000L + StartupTestKit.elapsed }
        StartupWindow.bootCountOf = { StartupTestKit.BOOT_COUNT }
        StartupWindow.onMainThread = { false }
        StartupWindow.shizukuNotInstalled = { false }
    }

    /** The saved file holds a value of the wrong type, so reading it throws (a corrupt or half-written file). */
    private fun corruptSavedWindow() { prefs().edit().clear().putString("opened_at_elapsed", "garbage").commit() }

    // ---- Kotlin HIGH: a failed first read is not "no window" ----

    @Test fun `an unreadable saved window is not 'no window' - no new window is opened over it, and it says why`() {
        open()
        newProcess()
        val savedOpenedAt = 5_000L
        prefs().edit().putString("opened_at_elapsed", "garbage").commit()
        assertFalse("nothing opens over a window that could not be read", open())
        assertTrue(log(), log().contains("SW_WINDOW_UNREADABLE"))
        assertTrue(log(), log().contains("SW_NOT_OPENED_UNREADABLE"))
        assertNull("nothing is held while it cannot be read", StartupWindow.currentOpen(app))
        assertEquals("the file was not overwritten", "garbage", prefs().getString("opened_at_elapsed", null))
        assertEquals(5_000L, savedOpenedAt)
    }

    @Test fun `the unreadable window is read again on the next call, and the same window is found once it can be read`() {
        open()
        val opened = StartupWindow.currentOpen(app)!!.openedAtElapsedMs
        newProcess()
        prefs().edit().putString("opened_at_elapsed", "garbage").commit()
        assertNull(StartupWindow.currentOpen(app))
        prefs().edit().putLong("opened_at_elapsed", opened).commit() // readable again
        val again = StartupWindow.currentOpen(app)
        assertNotNull("not cached as absent for the life of the process", again)
        assertEquals(opened, again!!.openedAtElapsedMs)
        assertEquals(1, Regex("SW_WINDOW_UNREADABLE").findAll(log()).count())
    }

    @Test fun `a gate over an unreadable window holds nothing, so the notice is posted as before`() {
        open()
        newProcess()
        corruptSavedWindow()
        assertEquals(StartupWindow.Gate.POST, StartupWindow.gate(app, Held.RECORDER_DOWN, ReadinessNotice.NEEDS_WIFI, "BOOT"))
    }

    // ---- process death: what survives, and that open and close are durable ----

    @Test fun `a window that was opened and a window that was closed both survive the process, because open and close are committed even on the main thread`() {
        StartupWindow.onMainThread = { true }
        open()
        newProcess()
        assertNotNull("the open was written to the file", StartupWindow.currentOpen(app))
        StartupWindow.onMainThread = { true }
        StartupWindow.close(app, Close.TIMED_OUT)
        newProcess()
        assertEquals("the close was written too: it does not reopen", Close.TIMED_OUT, StartupWindow.current(app)!!.closed)
        assertNull(StartupWindow.currentOpen(app))
    }

    @Test fun `a restarted process never reopens the same boot's window with a later start`() {
        open()
        val opened = StartupWindow.currentOpen(app)!!.openedAtElapsedMs
        StartupTestKit.elapsed += 40_000L
        newProcess()
        assertFalse(StartupWindow.openAtAppStart(app))
        assertEquals(opened, StartupWindow.currentOpen(app)!!.openedAtElapsedMs)
    }

    @Test fun `a boot that restarted inside the last window is said, and gets a fresh window`() {
        StartupWindow.noteFailedRun(app)
        open()
        StartupWindow.noteFailedRun(app)
        newProcess()
        StartupWindow.bootCountOf = { StartupTestKit.BOOT_COUNT + 1 } // rebooted before the window ended
        StartupTestKit.elapsed = 4_000L
        assertTrue(open())
        assertTrue(log(), log().contains("SW_PREVIOUS_UNFINISHED the last boot's start-up window never ended (1 failed runs)"))
        assertNotNull(StartupWindow.currentOpen(app))
    }

    // ---- GP M2: the end alarm ----

    @Test fun `opening the window arms one alarm at its hard end, closing it cancels it`() {
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        open()
        val scheduled = alarms.nextScheduledAlarm!!
        assertNotNull("an alarm is due for a killed process", scheduled)
        assertEquals(StartupTestKit.elapsed + StartupWindowPolicy.HARD_CAP_MS + StartupWindowAlarm.MARGIN_MS, scheduled.triggerAtTime)
        assertTrue("due at or after the hard cap, so the window is due when it fires", scheduled.triggerAtTime >= 5_000L + StartupWindowPolicy.HARD_CAP_MS)
        StartupWindow.close(app, Close.READY)
        assertNull("no alarm is left behind", alarms.nextScheduledAlarm)
    }

    @Test fun `a process killed mid-window and not restarted still tells - the alarm's receiver judges the window`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        open()
        StartupWindow.gate(app, Held.RECORDER_DOWN, ReadinessNotice.NEEDS_WIFI_TO_RESTART, "BOOT")
        newProcess() // the process died; the alarm starts a new one
        StartupTestKit.elapsed = 5_000L + StartupWindowPolicy.HARD_CAP_MS + StartupWindowAlarm.MARGIN_MS
        StartupWindowAlarmReceiver().onReceive(app, Intent(StartupWindowAlarm.ACTION).setClass(app, StartupWindowAlarmReceiver::class.java))
        assertEquals(1, ids().count { it == 4716 })
        assertTrue(log(), log().contains("SW_CLOSED HARD_CAP"))
    }

    @Test fun `the alarm after the window already ended does nothing`() {
        open()
        StartupWindow.close(app, Close.READY)
        StartupWindowAlarmReceiver().onReceive(app, Intent(StartupWindowAlarm.ACTION).setClass(app, StartupWindowAlarmReceiver::class.java))
        assertTrue(ids().isEmpty())
    }

    // ---- Kotlin MEDIUM: a notice that was not posted leaves the window open ----

    @Test fun `when the end notice was not posted the window stays open and says so, closed-and-nobody-told never happens`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        open()
        repeat(2) { StartupWindow.noteFailedRun(app) }
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS
        // the post is refused
        mockkObject(SilentFailureNotifier)
        every { SilentFailureNotifier.warnRecorderDownNow(any(), any()) } returns false
        StartupNotices.judge(app)
        assertTrue(ids().isEmpty())
        assertNotNull("still open for the next judgement", StartupWindow.currentOpen(app))
        assertTrue(log(), log().contains("SW_NOTICE_NOT_POSTED RECORDER_DOWN_4716"))
        assertFalse(log(), log().contains("SW_CLOSED"))
        // the next judgement, with posting possible again, tells and closes
        io.mockk.unmockkObject(SilentFailureNotifier)
        StartupNotices.judge(app)
        assertEquals(1, ids().count { it == 4716 })
        assertEquals(Close.TIMED_OUT, StartupWindow.current(app)!!.closed)
    }

    @Test fun `a notice that can never be posted ends the window after two hard caps, said once`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        open()
        StartupTestKit.elapsed += StartupWindowPolicy.HARD_CAP_MS
        mockkObject(SilentFailureNotifier)
        every { SilentFailureNotifier.warnRecorderDownNow(any(), any()) } returns false
        StartupNotices.judge(app)
        assertNotNull(StartupWindow.currentOpen(app))
        StartupTestKit.elapsed += StartupNotices.GIVE_UP_AFTER_MS
        StartupNotices.judge(app)
        assertNull(StartupWindow.currentOpen(app))
        assertTrue(log(), log().contains("SW_GAVE_UP RECORDER_DOWN_4716"))
    }

    // ---- Kotlin MEDIUM: ready takes down what the window's end posted ----

    @Test fun `a recorder that connects while the end notice goes out takes that notice down too`() {
        StartupTestKit.cause(ReadinessNotice.PAIRING_LOST)
        open()
        repeat(2) { StartupWindow.noteFailedRun(app) }
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS
        mockkObject(RecorderConnection)
        var polls = 0
        every { RecorderConnection.isConnected } answers { polls++ >= 1 } // down at the first read, up after the post
        StartupNotices.judge(app)
        assertFalse("the 4719 just posted is taken down: ${ids()}", 4719 in ids())
        assertEquals(Close.READY, StartupWindow.current(app)!!.closed)
    }

    @Test fun `ready after the window held a 'check Wireless debugging' takes 4739 and 4719 down, and leaves them alone when no window ended`() {
        open()
        StartupWindow.gate(app, Held.WD_CHECK, null, "WD_CHECK")
        StartupTestKit.stand(app, 4739)
        StartupTestKit.stand(app, 4719)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        assertFalse(4739 in ids())
        assertFalse(4719 in ids())
        // a later tick, no window to end: a standing 4739 from a refused write is a real warning, not touched
        StartupTestKit.stand(app, 4739)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        assertTrue(4739 in ids())
    }

    // ---- LOW: Shizuku not installed is a proven failure ----

    @Test fun `Shizuku that is not installed is told at once, not held for the window`() {
        AppPrefsShizuku.set(app)
        StartupTestKit.cause(ReadinessNotice.SHIZUKU_NOT_RUNNING)
        open()
        StartupWindow.shizukuNotInstalled = { true }
        assertTrue(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.SHIZUKU_NO_BIND))
        assertTrue(4716 in ids())
        assertEquals(Close.PROVEN_CAUSE, StartupWindow.current(app)!!.closed)
    }

    @Test fun `Shizuku that is installed but not running is still held`() {
        AppPrefsShizuku.set(app)
        StartupTestKit.cause(ReadinessNotice.SHIZUKU_NOT_RUNNING)
        open()
        assertFalse(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.SHIZUKU_NO_BIND))
        assertEquals(StartupWindow.currentOpen(app)?.closed, null)
    }

    @Test fun `the keep-alive notice names a Shizuku that is not installed at once`() {
        open()
        StartupWindow.shizukuNotInstalled = { true }
        assertEquals(ReadinessNotice.SHIZUKU_NOT_RUNNING, StartupWindow.shownNotice(app, ReadinessNotice.SHIZUKU_NOT_RUNNING, ready = false))
    }

    // ---- LOW: the first read stays off the looper ----

    @Test fun `the keep-alive notice built on the main thread makes no file read - the read starts elsewhere, the next text has it`() {
        open()
        newProcess()
        StartupWindow.onMainThread = { true }
        val queued = mutableListOf<() -> Unit>()
        StartupNotices.launcher = { queued += it }
        assertEquals("not read here: the cause as it is", ReadinessNotice.NEEDS_WIFI, StartupWindow.shownNotice(app, ReadinessNotice.NEEDS_WIFI, ready = false))
        assertEquals(1, queued.size)
        queued.single()()
        assertEquals(ReadinessNotice.STARTING, StartupWindow.shownNotice(app, ReadinessNotice.NEEDS_WIFI, ready = false))
    }

    // ---- LOW: one notice for one cause, the R1 runner's 4716 never beside 4719 ----

    @Test fun `the unknown Wireless debugging state at the end with a held check says 'check it' once`() {
        StartupTestKit.cause(ReadinessNotice.STARTING)
        open()
        repeat(2) { StartupWindow.noteFailedRun(app) }
        StartupWindow.gate(app, Held.WD_CHECK, null, "WD_CHECK")
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS
        StartupNotices.wdState = { WdState.NO_INFO }
        StartupNotices.judge(app)
        assertEquals(setOf(4739), ids())
    }

    private object AppPrefsShizuku {
        fun set(app: Application) = com.baba.callvault.data.AppPreferences(app).setPrivilegedMode(com.baba.callvault.data.PrivilegedMode.SHIZUKU)
    }
}
