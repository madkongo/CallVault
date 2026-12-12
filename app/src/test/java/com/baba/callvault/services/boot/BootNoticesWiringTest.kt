/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.AdbWriteBlockNotice
import com.baba.callvault.integrations.adb.PairingLoss
import com.baba.callvault.integrations.adb.WdAsk
import com.baba.callvault.integrations.adb.WdAsking
import com.baba.callvault.services.boot.StartupWindowPolicy.Close
import com.baba.callvault.services.recording.DownSource
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.system.health.SilentFailureNotifier
import io.mockk.unmockkAll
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

/** BabApps #538: each notice site asks the start-up window, and the sites that say "ready" call the one ready step. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootNoticesWiringTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private fun log() = StartupTestKit.log(app)
    private fun ids() = StartupTestKit.ids(app)

    @Before fun setUp() = StartupTestKit.reset(app)
    @After fun tearDown() { unmockkAll(); StartupWindow.resetForTest(); StartupNotices.resetForTest(); WdAsking.poster = { c, n -> SilentFailureNotifier.askWirelessDebuggingTurnedOff(c, n) } }

    private fun open() = StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)

    // ---- 4716 from the boot service, the Wi-Fi hold and the Shizuku first bind ----

    @Test fun `the boot run that fails inside the window posts no 4716 and says it is held`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        open()
        assertFalse(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT))
        assertFalse(4716 in ids())
        assertTrue(log(), log().contains("SW_HELD BOOT cause=NEEDS_WIFI_TO_RESTART"))
        assertFalse("Home is not told the recorder is down", com.baba.callvault.services.recording.RecorderDownState.alerted)
    }

    @Test fun `outside the window the same failure is posted as before`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        assertTrue(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT))
        assertTrue(4716 in ids())
    }

    @Test fun `ready before the end means no 4716 was ever shown`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI)
        open()
        SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.BOOT_SERVICE)
        assertTrue(ids().isEmpty())
        assertFalse(log(), log().contains("ALERT_SHOWN") || log().contains("recorder-down alert SHOWN"))
    }

    @Test fun `Shizuku's first bind that fails inside the window is held, a death is not`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        StartupTestKit.cause(ReadinessNotice.SHIZUKU_NO_BIND)
        open()
        assertFalse(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.SHIZUKU_NO_BIND))
        assertFalse(4716 in ids())
        StartupTestKit.cause(ReadinessNotice.SHIZUKU_NOT_RUNNING)
        assertTrue("a death is an event, not a slow start", SilentFailureNotifier.warnRecorderDownNow(app, DownSource.SHIZUKU_DIED))
        assertTrue(4716 in ids())
    }

    @Test fun `a cause start-up cannot fix is told at once and the window ends after its post`() {
        StartupTestKit.cause(ReadinessNotice.SHIZUKU_NO_PERMISSION)
        open()
        assertTrue(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.SHIZUKU_NO_BIND))
        assertTrue(4716 in ids())
        assertEquals(Close.PROVEN_CAUSE, StartupWindow.current(app)!!.closed)
    }

    @Test fun `a lost pairing outside the window posts 4719 alone, not 4716 beside it`() {
        StartupTestKit.cause(ReadinessNotice.PAIRING_LOST)
        assertTrue(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT))
        assertEquals(setOf(4719), ids())
    }

    // ---- 4719, 4736 and 4739 ----

    @Test fun `three pairing refusals inside the window post no 4719, a connect shows nothing ever, still lost at the end tells 4719 alone`() {
        StartupTestKit.cause(ReadinessNotice.PAIRING_LOST)
        open()
        repeat(PairingLoss.REFUSALS_BEFORE_LOST) { PairingLoss.recordRefusal(app) }
        assertTrue("the count goes on as always", PairingLoss.isLost(app))
        assertFalse(4719 in ids())
        // a connect resets the count and nothing was shown
        PairingLoss.recordConnected(app)
        assertFalse(PairingLoss.isLost(app))
        assertTrue(ids().isEmpty())
        // lost again, and it stays so until the end
        repeat(PairingLoss.REFUSALS_BEFORE_LOST) { PairingLoss.recordRefusal(app) }
        repeat(2) { StartupWindow.noteFailedRun(app) }
        StartupTestKit.elapsed += StartupWindowPolicy.STARTUP_GRACE_MS
        StartupNotices.judge(app)
        assertEquals(setOf(4719), ids())
    }

    @Test fun `a pairing lost outside the window is told at once as before`() {
        repeat(PairingLoss.REFUSALS_BEFORE_LOST) { PairingLoss.recordRefusal(app) }
        assertTrue(4719 in ids())
    }

    @Test fun `the 'check it' form of 4739 is held inside the window, 'turn it on' and 'cycle it' are not`() {
        open()
        AdbWriteBlockNotice.askToSwitchOn(app, WdAsk.CHECK)
        assertFalse(4739 in ids())
        AdbWriteBlockNotice.askToSwitchOn(app, WdAsk.SWITCH_ON)
        assertTrue("proven: the shell read says off", 4739 in ids())
    }

    @Test fun `the 'was that you' question is never held by the window - start-up cannot answer it, so it is asked at once`() {
        var posted = 0
        WdAsking.poster = { _, _ -> posted++; true }
        open()
        assertTrue(WdAsking.askOnce(app, nobodyKnows = true))
        assertEquals(1, posted)
        assertFalse(log(), log().contains("SW_HELD WD_ASK"))
        assertFalse("asked once for this ASKING", WdAsking.askOnce(app, nobodyKnows = true))
        assertEquals(1, posted)
    }

    // ---- 4742 and the late LOCKED_BOOT_COMPLETED (LateLockedBootRaceTest) ----

    @Test fun `a late locked-boot broadcast after both withdrawals posts nothing, and the ready step is the backstop`() {
        shadowOf(app.getSystemService(android.os.UserManager::class.java)).setUserUnlocked(true)
        LockedBootMirror.write(app, true)
        LockedBootNotice.cancel(app) // what the application class and BootReceiver already did
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertFalse(4742 in ids())
        // the guard beaten by some other route: the ready step takes it down and says so
        StartupTestKit.stand(app, 4742)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        assertFalse(4742 in ids())
        assertTrue(log(), log().contains("SW_LOCKED_NOTICE_FOUND_AFTER_UNLOCK"))
    }

    @Test fun `the outcome written after the count read is said by the ready step for this boot, and not for the next`() {
        val bootWall = StartupWindow.wallNow() - StartupWindow.elapsedNow()
        LockedBootMirror.noteLockedBoot(app, bootWall) // the late receiver noted this boot's wall clock
        BootUnlockGap.sayLockedBootOutcome(app, lockedWallMs = bootWall, bootWallMs = bootWall) // the count read first: nothing yet
        LockedBootMirror.noteOutcome(app, LockedBootMirror.Outcome.SKIPPED_ALREADY_UNLOCKED)
        LockedBootMirror.noteReceivedAtUptime(app, 33_000L)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        assertTrue(log(), log().contains("BG_LOCKED_LATE_SKIPPED the locked-boot broadcast reached the receiver 33s after the start"))
        assertEquals("read once: the next boot cannot repeat it", LockedBootMirror.Outcome.NOT_RUN, LockedBootMirror.takeOutcome(app))
    }

    @Test fun `an outcome of another boot is not claimed by the ready step`() {
        LockedBootMirror.noteLockedBoot(app, 1_000_000_000_000L) // an earlier boot's wall clock
        LockedBootMirror.noteOutcome(app, LockedBootMirror.Outcome.POSTED)
        StartupNotices.onRecorderReady(app, StartupNotices.ReadySource.KEEP_ALIVE)
        assertFalse(log(), log().contains("before the first unlock: notice posted"))
    }

    // ---- the repeat of BOOT_COMPLETED on Android 16 ----

    @Test fun `a second BOOT_COMPLETED in the same boot opens nothing and holds nothing`() {
        assertTrue(open())
        StartupWindow.close(app, Close.READY)
        StartupTestKit.elapsed += BootReceiver.FAKE_BOOT_UPTIME_LIMIT_MS + 1
        assertFalse(open())
        assertTrue(log(), log().contains("SW_NOT_REOPENED"))
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI)
        assertTrue("no window: posted as before", SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT))
    }

    // ---- what the production wiring does, by behaviour ----

    private class OrderContext(base: android.content.Context, private val app: Application) : android.content.ContextWrapper(base) {
        /** Whether the window already existed at the moment each service was asked to start. */
        val windowOpenAtStart = mutableListOf<Boolean>()
        override fun startForegroundService(service: Intent): android.content.ComponentName? {
            windowOpenAtStart += StartupWindow.currentOpen(app) != null
            throw IllegalStateException("not allowed")
        }
        override fun startService(service: Intent): android.content.ComponentName? {
            windowOpenAtStart += StartupWindow.currentOpen(app) != null
            throw IllegalStateException("not allowed")
        }
    }

    @Test fun `the boot receiver opens the window before the first service is asked to start, so no first run can fail ahead of it`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        val context = OrderContext(app, app)
        BootReceiver().also { it.uptimeMs = { 5_000L } }.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue("services were asked to start", context.windowOpenAtStart.size >= 3)
        assertTrue("the window existed at every start: ${context.windowOpenAtStart}", context.windowOpenAtStart.all { it })
        assertTrue(log(), log().contains("SW_OPENED start-up window opened by BOOT_RECEIVER"))
    }

    @Test fun `a first run that fails right after the boot broadcast is held and counted, not posted`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI_TO_RESTART)
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        BootReceiver().also { it.uptimeMs = { 5_000L } }.onReceive(OrderContext(app, app), Intent(Intent.ACTION_BOOT_COMPLETED))
        StartupNotices.onRunEnded(app, up = false, isCall = false, ledRun = true)
        assertFalse(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT))
        assertEquals(1, StartupWindow.currentOpen(app)!!.failedRuns)
        assertFalse(4716 in ids())
    }

    @Test fun `the keep-alive notice reads starting up while a start-up cause is held, then names the cause once the window ran out`() {
        open()
        assertEquals(ReadinessNotice.STARTING, StartupWindow.shownNotice(app, ReadinessNotice.NEEDS_WIFI, ready = false))
        StartupTestKit.elapsed += StartupWindowPolicy.HARD_CAP_MS
        assertEquals(ReadinessNotice.NEEDS_WIFI, StartupWindow.shownNotice(app, ReadinessNotice.NEEDS_WIFI, ready = false))
    }

    @Test fun `a window that ran out is judged by the tick's coalesced request, once however many ticks ask`() {
        StartupTestKit.cause(ReadinessNotice.SHIZUKU_NOT_RUNNING)
        val queued = mutableListOf<() -> Unit>()
        StartupNotices.launcher = { queued += it }
        open()
        StartupTestKit.elapsed += StartupWindowPolicy.HARD_CAP_MS
        repeat(3) { StartupNotices.requestJudge(app) }
        assertEquals("one judgement queued at a time", 1, queued.size)
        queued.single()()
        assertEquals(1, ids().count { it == 4716 })
        StartupNotices.requestJudge(app)
        assertEquals("the next request is accepted once the first has run", 2, queued.size)
    }

    @Test fun `a failure after the window ended is posted at once, nothing remembers the old boot hold`() {
        StartupTestKit.cause(ReadinessNotice.NEEDS_WIFI)
        open()
        StartupWindow.close(app, Close.TIMED_OUT)
        assertTrue(SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT))
        assertTrue(4716 in ids())
    }

    @Test fun `a run that failed for a caller that only joined another's run is not a second failed run`() {
        open()
        StartupNotices.onRunEnded(app, up = false, isCall = false, ledRun = true)
        repeat(2) { StartupNotices.onRunEnded(app, up = false, isCall = false, ledRun = false) }
        assertEquals("one real run, three callers", 1, StartupWindow.currentOpen(app)!!.failedRuns)
    }
}
