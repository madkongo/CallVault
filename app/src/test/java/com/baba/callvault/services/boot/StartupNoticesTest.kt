/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.services.boot.StartupWindowPolicy.Close
import com.baba.callvault.services.boot.StartupWindowPolicy.Held
import com.baba.callvault.services.recording.DownSource
import com.baba.callvault.services.recording.BackupChecks
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.system.health.SilentFailureNotifier
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #538: the ready step, the end of the window (one notice for the cause), and the call that rings during it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StartupNoticesTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private fun log() = StartupTestKit.log(app)
    private fun ids() = StartupTestKit.ids(app)

    @Before fun setUp() = StartupTestKit.reset(app)
    @After fun tearDown() { unmockkAll(); StartupWindow.resetForTest(); StartupNotices.resetForTest() }

    private fun openWindowWithRuns(runs: Int) {
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        repeat(runs) { StartupWindow.noteFailedRun(app) }
    }

    // ---- the ready step (ReadyClearsEveryCantRecordTest) ----

    @Test fun `ready takes down 4716, 4742 and 4741 and leaves the Ready notice alone`() {
        listOf(4716, 4742, 4741, 4720).forEach { StartupTestKit.stand(app, it) }
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        assertEquals(setOf(4720), ids())
    }

    @Test fun `a can't-record notice found standing at ready is a quirk and said`() {
        StartupTestKit.stand(app, 4716)
        StartupTestKit.stand(app, 4742)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        assertTrue(log(), log().contains("SW_CLEARED_AT_READY RECORDER_DOWN_4716"))
        assertTrue(log(), log().contains("SW_LOCKED_NOTICE_FOUND_AFTER_UNLOCK"))
    }

    @Test fun `4741 stays while the keep-alive is not running, whatever brought the recorder up, and says so once`() {
        StartupNotices.keepAliveRunning = { false }
        StartupTestKit.stand(app, 4741)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.APP_START)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.APP_START)
        assertTrue(4741 in ids())
        assertEquals(1, Regex("SW_KEEPALIVE_DOWN_KEPT").findAll(log()).count())
    }

    @Test fun `ready closes the window once, logs the time to ready and the runs, and drops what was held`() {
        openWindowWithRuns(2)
        StartupWindow.gate(app, Held.PAIRING_LOST, ReadinessNotice.PAIRING_LOST, "PAIRING")
        StartupTestKit.elapsed += 58_000L
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        assertTrue(log(), log().contains("SW_READY_AFTER 58s and 2 failed runs, ready seen by KEEP_ALIVE"))
        assertEquals(1, Regex("SW_READY_AFTER").findAll(log()).count())
        assertTrue(log(), log().contains("SW_HELD_DROPPED PAIRING_LOST was held and is never shown (READY)"))
        assertEquals(Close.READY, StartupWindow.current(app)!!.closed)
    }

    @Test fun `the invariant holds at every step of a boot that fails twice and then recovers`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        var ready = false
        fun assertNoCantRecordNextToReady(step: String) {
            if (ready) assertTrue("$step: ${ids()}", ids().none { it == 4716 || it == 4742 || it == 4741 })
        }
        // down: the boot run fails, held
        StartupWindow.noteFailedRun(app)
        assertFalse(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT))
        assertNoCantRecordNextToReady("down 1")
        assertFalse(4716 in ids())
        // down again
        StartupTestKit.elapsed += 70_000L
        StartupWindow.noteFailedRun(app)
        assertFalse(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT_HELD))
        assertFalse(4716 in ids())
        // ready
        StartupTestKit.stand(app, 4742)
        ready = true
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        assertNoCantRecordNextToReady("ready")
        assertEquals(Close.READY, StartupWindow.current(app)!!.closed)
    }

    // ---- the end of the window (BootAlertHeldTest, PairingLostHeldTest) ----

    @Test fun `a window that is not due posts nothing, and one that is due posts ONE 4716 for its cause`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        openWindowWithRuns(1)
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS + 1
        StartupNotices.judge(app)
        assertFalse("one failed run is not enough on time alone", 4716 in ids())
        StartupWindow.noteFailedRun(app)
        StartupNotices.judge(app)
        assertEquals(1, ids().count { it == 4716 })
        assertTrue(log(), log().contains("SW_CLOSED TIMED_OUT after"))
        assertTrue(log(), log().contains("SW_NOTICE RECORDER_DOWN_4716 for cause=NEEDS_WIFI_TO_RESTART at the window's end: posted=true"))
        StartupNotices.judge(app)
        assertEquals("closed once, told once", 1, Regex("SW_NOTICE").findAll(log()).count())
    }

    @Test fun `the hard cap tells with no runs at all, a Doze or a dead process`() {
        StartupTestKit.cause(ReadinessNotice.SHIZUKU_NOT_RUNNING)
        openWindowWithRuns(0)
        StartupTestKit.elapsed += StartupWindowPolicy.HARD_CAP_MS
        StartupNotices.judge(app)
        assertTrue(4716 in ids())
        assertTrue(log(), log().contains("SW_CLOSED HARD_CAP"))
    }

    @Test fun `a lost pairing is told as 4719 alone, never with a 4716 on top`() {
        StartupTestKit.cause(ReadinessNotice.PAIRING_LOST)
        openWindowWithRuns(2)
        StartupWindow.gate(app, Held.PAIRING_LOST, ReadinessNotice.PAIRING_LOST, "PAIRING")
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS
        StartupNotices.judge(app)
        assertEquals(setOf(4719), ids())
        assertTrue(log(), log().contains("SW_NOTICE PAIRING_LOST_4719"))
    }

    @Test fun `an unreadable Wireless debugging state with a held check is told as the check-it 4739, when no better cause is named`() {
        StartupTestKit.cause(ReadinessNotice.STARTING)
        openWindowWithRuns(2)
        StartupWindow.gate(app, Held.WD_CHECK, null, "WD_CHECK")
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS
        StartupNotices.wdState = { WdState.UNKNOWN }
        StartupNotices.judge(app)
        assertEquals(setOf(4739), ids())
        assertTrue(log(), log().contains("SW_NOTICE WD_CHECK_4739"))
    }

    @Test fun `an unreadable Wireless debugging state does not hide a named cause - 4716 with its words, the check dropped`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        openWindowWithRuns(2)
        StartupWindow.gate(app, Held.WD_CHECK, null, "WD_CHECK")
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS
        StartupNotices.wdState = { WdState.UNKNOWN }
        StartupNotices.judge(app)
        assertEquals(setOf(4716), ids())
        assertTrue(log(), log().contains("SW_HELD_DROPPED WD_CHECK was held and is never shown (TIMED_OUT)"))
    }

    @Test fun `proven off wireless debugging with a held check posts 4739 only`() {
        StartupTestKit.cause(ReadinessNotice.STARTING)
        openWindowWithRuns(2)
        StartupWindow.gate(app, Held.WD_CHECK, null, "WD_CHECK")
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS
        StartupNotices.wdState = { WdState.OFF }
        StartupNotices.judge(app)
        assertEquals(setOf(4739), ids())
    }

    @Test fun `recording switched off ends the window and tells nobody`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI)
        openWindowWithRuns(2)
        StartupWindow.gate(app, Held.RECORDER_DOWN, ReadinessNotice.NEEDS_WIFI, "BOOT")
        AppPreferences(app).setRecordingState(RecordingState.STOPPED)
        StartupTestKit.elapsed += StartupWindowPolicy.HARD_CAP_MS
        StartupNotices.judge(app)
        assertTrue(ids().isEmpty())
        assertTrue(log(), log().contains("SW_CLOSED SWITCHED_OFF"))
        assertTrue(log(), log().contains("SW_HELD_DROPPED RECORDER_DOWN was held and is never shown (SWITCHED_OFF)"))
    }

    @Test fun `only during calls idles the recorder on purpose, so the window ends and tells nobody`() {
        StartupTestKit.cause(ReadinessNotice.ARMED_FOR_CALLS)
        openWindowWithRuns(0)
        StartupNotices.judge(app, Close.CALL_BRINGUP_FAILED)
        assertTrue(ids().isEmpty())
        assertTrue(log(), log().contains("SW_CLOSED SWITCHED_OFF"))
    }

    @Test fun `a judgement that throws leaves the window open to be judged again and says so`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI)
        openWindowWithRuns(2)
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS
        io.mockk.every { com.baba.callvault.services.recording.ReadinessNoticeText.downTextNow(any(), any()) } throws IllegalStateException("x")
        StartupNotices.judge(app)
        assertTrue(log(), log().contains("SW_JUDGE_FAILED"))
        assertTrue("never closed but nobody told", StartupWindow.currentOpen(app) != null)
    }

    // ---- a call rings during the window (design section 5.2) ----

    @Test fun `a call's bring-up that fails ends the window at once and tells the cause during the call`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        openWindowWithRuns(0)
        StartupNotices.onRunEnded(app, up = false, isCall = true, ledRun = true)
        assertTrue(4716 in ids())
        assertTrue(log(), log().contains("SW_CLOSED CALL_BRINGUP_FAILED"))
    }

    @Test fun `a call's bring-up that succeeds says nothing and ends the window ready`() {
        openWindowWithRuns(0)
        StartupNotices.onRunEnded(app, up = true, isCall = true, ledRun = true)
        assertTrue(ids().isEmpty())
        assertEquals(Close.READY, StartupWindow.current(app)!!.closed)
    }

    @Test fun `a background run that fails is one more failed run, not an alert`() {
        openWindowWithRuns(0)
        StartupNotices.onRunEnded(app, up = false, isCall = false, ledRun = true)
        assertEquals(1, StartupWindow.currentOpen(app)!!.failedRuns)
        assertTrue(ids().isEmpty())
    }

    @Test fun `with no window a run costs nothing and logs nothing`() {
        StartupNotices.onRunEnded(app, up = false, isCall = true, ledRun = true)
        StartupNotices.onRunEnded(app, up = true, isCall = false, ledRun = true)
        assertTrue(ids().isEmpty())
        assertFalse(log().contains("SW_"))
    }

    // ---- the process is killed mid-start (WindowSurvivesProcessDeathTest) ----

    @Test fun `a window that ran out while no process was up still tells, from the backup alarm`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        openWindowWithRuns(1)
        StartupWindow.resetForTest()
        StartupTestKit.elapsed += 10 * 60_000L // the process is gone for ten minutes
        StartupWindow.elapsedNow = { StartupTestKit.elapsed }
        StartupWindow.wallNow = { 1_700_000_000_000L + StartupTestKit.elapsed }
        StartupWindow.bootCountOf = { StartupTestKit.BOOT_COUNT }
        BackupChecks.checks.forEach { it.run(app) }
        assertEquals(1, ids().count { it == 4716 })
        assertTrue(log(), log().contains("SW_CLOSED HARD_CAP"))
        assertNull(StartupWindow.currentOpen(app))
    }
}
