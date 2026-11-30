/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.ShizukuBind
import com.baba.callvault.server.ShizukuCounters
import com.baba.callvault.server.ShizukuRecorderHealth
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.server.ShizukuStatusCache
import com.baba.callvault.services.recording.ReadinessNotice.MIC_OFF
import com.baba.callvault.services.recording.ReadinessNotice.READY
import com.baba.callvault.services.recording.ReadinessNotice.AUTO_BLOCKER
import com.baba.callvault.services.recording.ReadinessNotice.SHIZUKU_KILLED
import com.baba.callvault.services.recording.ReadinessNotice.SHIZUKU_NO_BIND
import com.baba.callvault.services.recording.ReadinessNotice.SHIZUKU_NO_PERMISSION
import com.baba.callvault.services.recording.ReadinessNotice.SHIZUKU_NOT_RUNNING
import com.baba.callvault.services.recording.ReadinessNotice.STARTING
import com.baba.callvault.services.recording.ReadinessNotice.STUCK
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

/**
 * G07-B §3.2 (N2-074, #360): in Shizuku mode the notice says what failed, from Shizuku's cached status and the recorder's own
 * health, first match wins; an unknown status claims no Shizuku cause; standalone never produces the four Shizuku values.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuNoticeDecisionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val none = ShizukuRecorderHealth.Counts(bindTimeouts = 0, deathsAfterBind = 0)

    private fun of(
        status: ShizukuStatus?,
        counts: ShizukuRecorderHealth.Counts = none,
        ready: Boolean = false,
        micOff: Boolean = false,
        phoneOff: Boolean = false,
        autoBlocked: Boolean = false,
        shizukuDied: Boolean = false,
        stuck: Boolean = false,
    ) = ReadinessNotice.ofShizuku(ready, micOff, phoneOff, autoBlocked, status, counts, shizukuDied, stuck)

    @Before
    fun setUp() = clean()

    @After
    fun tearDown() = clean()

    private fun clean() {
        RecorderDownState.alerted = false
        ShizukuStatusCache.resetForTest()
        ShizukuRecorderHealth.reset()
        ShizukuDownDiagnosis.resetForTest()
        DaemonKeepAliveService.stuckRecovery.reset()
        DaemonKeepAliveService.shizukuRecovery.reset()
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    // ---- the decision table, one row per test ----

    @Test fun `ready with the mic off is MIC_OFF`() = assertEquals(MIC_OFF, of(ShizukuStatus.READY, ready = true, micOff = true))
    @Test fun `ready is READY whatever the health says`() = assertEquals(READY, of(ShizukuStatus.NOT_RUNNING, ShizukuRecorderHealth.Counts(3, 3), ready = true))
    @Test fun `Auto Blocker outranks every Shizuku cause`() = assertEquals(AUTO_BLOCKER, of(ShizukuStatus.NOT_RUNNING, autoBlocked = true))
    @Test fun `not installed reads as not running`() = assertEquals(SHIZUKU_NOT_RUNNING, of(ShizukuStatus.NOT_INSTALLED))
    @Test fun `not running is SHIZUKU_NOT_RUNNING`() = assertEquals(SHIZUKU_NOT_RUNNING, of(ShizukuStatus.NOT_RUNNING))
    @Test fun `no permission is SHIZUKU_NO_PERMISSION`() = assertEquals(SHIZUKU_NO_PERMISSION, of(ShizukuStatus.NO_PERMISSION))
    @Test fun `running with two quick deaths is SHIZUKU_KILLED`() = assertEquals(SHIZUKU_KILLED, of(ShizukuStatus.READY, ShizukuRecorderHealth.Counts(0, 2)))
    @Test fun `running with two bind timeouts is SHIZUKU_NO_BIND`() = assertEquals(SHIZUKU_NO_BIND, of(ShizukuStatus.READY, ShizukuRecorderHealth.Counts(2, 0)))
    @Test fun `running with one bind timeout names nothing (r2, L5)`() = assertEquals(STARTING, of(ShizukuStatus.READY, ShizukuRecorderHealth.Counts(1, 0)))
    @Test fun `KILLED outranks NO_BIND`() = assertEquals(SHIZUKU_KILLED, of(ShizukuStatus.READY, ShizukuRecorderHealth.Counts(4, 2)))
    @Test fun `one death alone names nothing`() = assertEquals(STARTING, of(ShizukuStatus.READY, ShizukuRecorderHealth.Counts(0, 1)))
    @Test fun `running with neither is STARTING`() = assertEquals(STARTING, of(ShizukuStatus.READY))
    @Test fun `running with neither and a stuck Shizuku streak is STUCK`() = assertEquals(STUCK, of(ShizukuStatus.READY, stuck = true))
    @Test fun `unknown status claims no Shizuku cause even with counts`() = assertEquals(STARTING, of(null, ShizukuRecorderHealth.Counts(5, 5)))
    @Test fun `unknown status and a stuck streak is STUCK`() = assertEquals(STUCK, of(null, stuck = true))
    @Test fun `a death event outranks a cached READY`() = assertEquals(SHIZUKU_NOT_RUNNING, of(ShizukuStatus.READY, ShizukuRecorderHealth.Counts(1, 2), shizukuDied = true))

    // ---- through ReadinessNoticeText.current: the real cache, health and streaks ----

    private fun shizukuMode() = AppPreferences(context).setPrivilegedMode(PrivilegedMode.SHIZUKU)

    @Test
    fun `current reads the fresh cache and the health`() {
        shizukuMode()
        ShizukuStatusCache.record(ShizukuStatus.READY, SystemClock.elapsedRealtime())
        repeat(2) { ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut) }

        assertEquals(SHIZUKU_NO_BIND, ReadinessNoticeText.current(context, ready = false))
    }

    @Test
    fun `a cache older than three minutes is unknown`() {
        shizukuMode()
        val now = SystemClock.elapsedRealtime()
        ShizukuStatusCache.record(ShizukuStatus.NOT_RUNNING, now - ShizukuStatusCache.FRESH_MS - 1)

        assertNull(ShizukuStatusCache.fresh(now))
        assertEquals(STARTING, ReadinessNoticeText.current(context, ready = false))
    }

    @Test
    fun `the died hint names not running over a fresh READY`() {
        shizukuMode()
        ShizukuStatusCache.record(ShizukuStatus.READY, SystemClock.elapsedRealtime())

        assertEquals(SHIZUKU_NOT_RUNNING, ReadinessNoticeText.current(context, ready = false, hint = CauseHint.SHIZUKU_DIED))
    }

    @Test
    fun `standalone never produces a Shizuku value`() {
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        ShizukuStatusCache.record(ShizukuStatus.NOT_RUNNING, SystemClock.elapsedRealtime())
        repeat(3) { ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut) }

        val notice = ReadinessNoticeText.current(context, ready = false, hint = CauseHint.SHIZUKU_DIED)

        assertFalse(notice.name, notice.name.startsWith("SHIZUKU_"))
    }

    // ---- the two streaks are separate ----

    @Test
    fun `standalone failures never mark Shizuku stuck`() {
        shizukuMode()
        repeat(3) { DaemonKeepAliveService.stuckRecovery.onAttemptFailed() }

        assertEquals(STARTING, ReadinessNoticeText.current(context, ready = false))
        assertFalse(DaemonKeepAliveService.isRecoveryStuck(shizukuMode = true))
    }

    @Test
    fun `Shizuku failures never mark standalone stuck, so its first relaunch is not a rebuild`() {
        repeat(3) { DaemonKeepAliveService.shizukuRecovery.onAttemptFailed() }

        assertTrue(DaemonKeepAliveService.isRecoveryStuck(shizukuMode = true))
        assertFalse(DaemonKeepAliveService.isRecoveryStuck(shizukuMode = false))
        assertEquals(
            RecoveryStep.CONNECT,
            DaemonKeepAliveService.stuckRecovery.nextStep(wirelessDebuggingEnabled = true, usbDebuggingEnabled = false, loopbackArmed = false),
        )
    }

    // ---- the health counts and their resets ----

    @Test
    fun `only StartFailed and BindTimedOut count`() {
        listOf(
            ShizukuBind.ModeChanged, ShizukuBind.LockTimedOut, ShizukuBind.StaleRetiredOut, ShizukuBind.NotReady(ShizukuStatus.NO_PERMISSION),
        ).forEach(ShizukuRecorderHealth::onBindOutcome)
        assertEquals(0, ShizukuRecorderHealth.counts().bindTimeouts)

        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.StartFailed)
        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut)
        assertEquals(2, ShizukuRecorderHealth.counts().bindTimeouts)
    }

    @Test
    fun `a death within ten minutes of a bind counts, a later one does not`() {
        ShizukuRecorderHealth.onConnected(1_000)
        ShizukuRecorderHealth.onRecorderDied(1_000 + ShizukuRecorderHealth.DEATH_WINDOW_MS)
        ShizukuRecorderHealth.onConnected(2_000_000)
        ShizukuRecorderHealth.onRecorderDied(2_000_000 + 60_000)
        assertEquals(2, ShizukuRecorderHealth.counts().deathsAfterBind)

        ShizukuRecorderHealth.onConnected(5_000_000)
        ShizukuRecorderHealth.onRecorderDied(5_000_000 + ShizukuRecorderHealth.DEATH_WINDOW_MS + 1)
        assertEquals(0, ShizukuRecorderHealth.counts().deathsAfterBind)
    }

    @Test
    fun `a death with no bind seen is not counted`() {
        ShizukuRecorderHealth.onRecorderDied(5_000)
        assertEquals(0, ShizukuRecorderHealth.counts().deathsAfterBind)
    }

    @Test
    fun `a fresh binder clears the bind count but not the deaths`() {
        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut)
        ShizukuRecorderHealth.onConnected(0)
        ShizukuRecorderHealth.onRecorderDied(10)

        ShizukuRecorderHealth.onConnected(20)

        assertEquals(ShizukuRecorderHealth.Counts(bindTimeouts = 0, deathsAfterBind = 1), ShizukuRecorderHealth.counts())
    }

    @Test
    fun `a mode change resets the health and the Shizuku streak`() {
        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut)
        ShizukuRecorderHealth.onConnected(0)
        ShizukuRecorderHealth.onRecorderDied(10)
        repeat(3) { DaemonKeepAliveService.shizukuRecovery.onAttemptFailed() }

        ShizukuCounters.resetForModeChange()

        assertEquals(none, ShizukuRecorderHealth.counts())
        assertFalse(DaemonKeepAliveService.isRecoveryStuck(shizukuMode = true))
    }

    // ---- the always-on cause line ----

    @Test
    fun `the cause line is written once per change of cause, not per refresh`() {
        shizukuMode()
        var status = ShizukuStatus.READY
        repeat(3) { ShizukuDownDiagnosis.refresh(context, readStatus = { status }) }
        repeat(2) { ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut) }
        repeat(2) { ShizukuDownDiagnosis.refresh(context, readStatus = { status }) }
        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut) // a count change alone is not a new cause
        ShizukuDownDiagnosis.refresh(context, readStatus = { status })
        status = ShizukuStatus.NOT_RUNNING
        ShizukuDownDiagnosis.refresh(context, readStatus = { status })

        val lines = UsbDebuggingEvents.readForReport(context).orEmpty().lines().filter { "shizuku cause:" in it }
        assertEquals(lines.joinToString("\n"), 3, lines.size)
        assertTrue(lines[0], lines[0].endsWith("shizuku cause: STARTING (status=READY, bindTimeouts=0, deathsAfterBind=0)"))
        assertTrue(lines[1], lines[1].endsWith("shizuku cause: SHIZUKU_NO_BIND (status=READY, bindTimeouts=2, deathsAfterBind=0)"))
        assertTrue(lines[2], lines[2].contains("shizuku cause: SHIZUKU_NOT_RUNNING (status=NOT_RUNNING"))
    }

    @Test
    fun `a failed status read records nothing and the line says unknown once the cache is gone`() {
        shizukuMode()

        ShizukuDownDiagnosis.refresh(context, readStatus = { null })

        assertNull(ShizukuStatusCache.fresh(SystemClock.elapsedRealtime()))
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("shizuku cause: STARTING (status=unknown"))
    }

    @Test
    fun `standalone writes no cause line and reads no status`() {
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.STANDALONE)
        var asked = false

        ShizukuDownDiagnosis.refresh(context, readStatus = { asked = true; ShizukuStatus.READY })

        assertFalse(asked)
        assertFalse(UsbDebuggingEvents.readForReport(context).orEmpty().contains("shizuku cause:"))
    }
}
