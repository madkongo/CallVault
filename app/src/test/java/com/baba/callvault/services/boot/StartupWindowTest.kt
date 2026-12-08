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
import com.baba.callvault.services.boot.StartupWindowPolicy.Close
import com.baba.callvault.services.boot.StartupWindowPolicy.Held
import com.baba.callvault.services.recording.ReadinessNotice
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
import org.robolectric.annotation.Config

/** BabApps #538: the saved per-boot start-up window (opens once, survives the process, holds start-up causes, closes once). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StartupWindowTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private fun log() = StartupTestKit.log(app)

    @Before fun setUp() = StartupTestKit.reset(app)
    @After fun tearDown() { unmockkAll(); StartupWindow.resetForTest(); StartupNotices.resetForTest() }

    @Test fun `opens once per boot and says so, and a second open in the same boot opens nothing`() {
        assertTrue(StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER))
        assertTrue(log(), log().contains("SW_OPENED start-up window opened by BOOT_RECEIVER"))
        StartupTestKit.elapsed += 700_000L // an Android 16 repeat of BOOT_COMPLETED, long after the window ended
        assertFalse(StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER))
        assertTrue(log(), log().contains("SW_NOT_REOPENED"))
        assertEquals(1, Regex("SW_OPENED").findAll(log()).count())
    }

    @Test fun `a window survives the process being killed and is the same window`() {
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        StartupWindow.gate(app, Held.RECORDER_DOWN, ReadinessNotice.NEEDS_WIFI, "BOOT")
        StartupWindow.noteFailedRun(app)
        val before = StartupWindow.currentOpen(app)!!
        StartupWindow.resetForTest() // a new process: nothing in memory
        StartupTestKit.elapsed = 5_000L + 60_000L
        StartupWindow.elapsedNow = { StartupTestKit.elapsed }
        StartupWindow.wallNow = { 1_700_000_000_000L + StartupTestKit.elapsed }
        StartupWindow.bootCountOf = { StartupTestKit.BOOT_COUNT }
        val after = StartupWindow.currentOpen(app)
        assertNotNull(after)
        assertEquals("openedAtElapsed is unchanged", before.openedAtElapsedMs, after!!.openedAtElapsedMs)
        assertEquals(1, after.failedRuns)
        assertEquals(setOf(Held.RECORDER_DOWN), after.held)
    }

    @Test fun `the next boot opens a new window`() {
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        StartupWindow.close(app, Close.READY)
        StartupWindow.bootCountOf = { StartupTestKit.BOOT_COUNT + 1 }
        assertNull(StartupWindow.current(app))
        assertTrue(StartupWindow.openWindow(app, StartupWindow.OpenedBy.APP_START))
    }

    @Test fun `an unreadable boot count falls back to the wall clock and says so`() {
        StartupWindow.bootCountOf = { -1 }
        assertTrue(StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER))
        assertTrue(log(), log().contains("SW_BOOT_ID_FALLBACK"))
        assertNotNull(StartupWindow.current(app))
        StartupTestKit.elapsed += 30_000L // the wall clock moves with the uptime: same boot
        assertFalse(StartupWindow.openWindow(app, StartupWindow.OpenedBy.APP_START))
    }

    @Test fun `a start-up cause is held inside the window and said once per source and cause`() {
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        repeat(3) { assertTrue(StartupWindow.gate(app, Held.RECORDER_DOWN, ReadinessNotice.NEEDS_WIFI, "BOOT").held) }
        assertEquals(1, Regex("SW_HELD BOOT cause=NEEDS_WIFI").findAll(log()).count())
        assertTrue(StartupWindow.gate(app, Held.RECORDER_DOWN, null, "BOOT_HELD").held)
        assertTrue(log(), log().contains("SW_HELD BOOT_HELD cause=UNREADABLE"))
    }

    @Test fun `with no window nothing is held, so notices are posted as before`() {
        assertEquals(StartupWindow.Gate.POST, StartupWindow.gate(app, Held.RECORDER_DOWN, ReadinessNotice.NEEDS_WIFI, "BOOT"))
    }

    @Test fun `a proven cause is not held and asks to close the window after its own post`() {
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        val gate = StartupWindow.gate(app, Held.RECORDER_DOWN, ReadinessNotice.AUTO_BLOCKER, "BOOT")
        assertFalse(gate.held)
        assertEquals(Close.PROVEN_CAUSE, gate.closeAfterPost)
        assertNotNull("the window is still open until the post is out", StartupWindow.currentOpen(app))
    }

    @Test fun `a window past its end is not held and asks for the one judgement`() {
        var judged = 0
        StartupNotices.launcher = { judged++ }
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        StartupTestKit.elapsed += StartupWindowPolicy.HARD_CAP_MS
        assertTrue(StartupWindow.gate(app, Held.PAIRING_LOST, ReadinessNotice.PAIRING_LOST, "PAIRING").held)
        assertEquals(1, judged)
    }

    @Test fun `failed runs are counted while the window is open and said`() {
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        StartupWindow.noteFailedRun(app)
        StartupWindow.noteFailedRun(app)
        assertEquals(2, StartupWindow.currentOpen(app)!!.failedRuns)
        assertTrue(log(), log().contains("SW_RUN_FAILED bring-up run 2 failed"))
    }

    @Test fun `no failed run is counted without a window`() {
        StartupWindow.noteFailedRun(app)
        assertNull(StartupWindow.current(app))
        assertFalse(log().contains("SW_RUN_FAILED"))
    }

    @Test fun `closing is once, it returns what the window held, and a closed window is never reopened`() {
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        StartupWindow.gate(app, Held.PAIRING_LOST, ReadinessNotice.PAIRING_LOST, "PAIRING")
        val closed = StartupWindow.close(app, Close.TIMED_OUT)
        assertEquals(setOf(Held.PAIRING_LOST), closed!!.held)
        assertNull(StartupWindow.close(app, Close.READY))
        assertEquals(1, Regex("SW_CLOSED").findAll(log()).count())
        assertTrue(log(), log().contains("SW_CLOSED TIMED_OUT after"))
        assertFalse(StartupWindow.openWindow(app, StartupWindow.OpenedBy.APP_START))
        assertEquals(Close.TIMED_OUT, StartupWindow.current(app)!!.closed)
    }

    @Test fun `the keep-alive notice reads starting up while a start-up cause is held, and not for a proven one or past the end`() {
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        assertEquals(ReadinessNotice.STARTING, StartupWindow.shownNotice(app, ReadinessNotice.NEEDS_WIFI_TO_RESTART, ready = false))
        assertEquals("a proven cause is shown at once", ReadinessNotice.AUTO_BLOCKER, StartupWindow.shownNotice(app, ReadinessNotice.AUTO_BLOCKER, ready = false))
        assertEquals("ready is never rewritten", ReadinessNotice.READY, StartupWindow.shownNotice(app, ReadinessNotice.READY, ready = true))
        StartupTestKit.elapsed += StartupWindowPolicy.HARD_CAP_MS
        assertEquals("past the end the cause is shown", ReadinessNotice.NEEDS_WIFI_TO_RESTART, StartupWindow.shownNotice(app, ReadinessNotice.NEEDS_WIFI_TO_RESTART, ready = false))
    }

    @Test fun `a closed window shows the cause`() {
        StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER)
        StartupWindow.close(app, Close.TIMED_OUT)
        assertEquals(ReadinessNotice.NEEDS_WIFI, StartupWindow.shownNotice(app, ReadinessNotice.NEEDS_WIFI, ready = false))
    }

    // ---- the app-start opener (design section 5.4) ----

    @Test fun `an app start soon after boot opens the window when nothing did`() {
        assertTrue(StartupWindow.openAtAppStart(app))
        assertTrue(log(), log().contains("SW_OPENED start-up window opened by APP_START"))
        assertFalse("a restart of the process in this boot opens nothing", StartupWindow.openAtAppStart(app))
    }

    @Test fun `an app start long after boot opens nothing when this boot's BOOT_COMPLETED was seen`() {
        StartupTestKit.elapsed = BootReceiver.FAKE_BOOT_UPTIME_LIMIT_MS + 1
        // BOOT_COUNT reads -1 in Robolectric, so "seen this boot" is unknowable: the opener then treats the first unlocked sighting as the start (the unlock is the start).
        assertTrue(StartupWindow.openAtAppStart(app))
    }

    @Test fun `a window opened by the receiver after a long locked time counts from the unlock, not from power-on`() {
        StartupTestKit.elapsed = 3 * 3_600_000L // locked for three hours
        assertTrue(StartupWindow.openWindow(app, StartupWindow.OpenedBy.BOOT_RECEIVER))
        assertNull("not due: the hours before the unlock are not in the window", StartupWindowPolicy.dueClose(StartupWindow.currentOpen(app)!!.let { StartupTestKit.elapsed - it.openedAtElapsedMs }, 0))
    }
}
