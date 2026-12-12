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
import com.baba.callvault.server.ShizukuRecorderHealth
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.server.ShizukuStatusCache
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G07-B r2: L3 (a repeat outage writes its cause line), L4 (a reading is dated before it is taken), L5 (decided), L6 (RED for the round-1 rules). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuDiagnosisRound2Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        clean()
        AppPreferences(context).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() = clean()

    private fun clean() {
        RecorderDownState.resetForTest()
        ShizukuStatusCache.resetForTest()
        ShizukuRecorderHealth.reset()
        ShizukuDownDiagnosis.resetForTest()
        DaemonKeepAliveService.stuckRecovery.reset()
        DaemonKeepAliveService.shizukuRecovery.reset()
    }

    private fun causeLines() = UsbDebuggingEvents.readForReport(context).orEmpty().lines().filter { "shizuku cause:" in it }

    private fun noticeNow() = ReadinessNoticeText.current(context, ready = false)

    // ---- L3 ----

    @Test
    fun `a second outage with the same cause writes its line again once the recorder was back`() {
        ShizukuDownDiagnosis.refresh(context, readStatus = { ShizukuStatus.READY })
        ShizukuDownDiagnosis.onRecorderUp()

        ShizukuDownDiagnosis.refresh(context, readStatus = { ShizukuStatus.READY })

        assertEquals(causeLines().joinToString("\n"), 2, causeLines().size)
    }

    // ---- L4 ----

    @Test
    fun `a reading is dated when the read began, not when it returned`() {
        var clock = 100L
        ShizukuDownDiagnosis.refresh(context, readStatus = { clock = 200L; ShizukuStatus.READY }, nowMs = { clock })

        // Dated 100: one FRESH_MS after 200 it is already older than FRESH_MS.
        assertNull(ShizukuStatusCache.fresh(200L + ShizukuStatusCache.FRESH_MS))
    }

    // ---- L5 (decided) ----

    @Test
    fun `one bind timeout names nothing, two in a row name NO_BIND`() {
        ShizukuStatusCache.record(ShizukuStatus.READY, SystemClock.elapsedRealtime())
        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut)
        assertEquals(ReadinessNotice.STARTING, noticeNow())

        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut)
        assertEquals(ReadinessNotice.SHIZUKU_NO_BIND, noticeNow())
    }

    @Test
    fun `a bind between two timeouts breaks the run`() {
        ShizukuStatusCache.record(ShizukuStatus.READY, SystemClock.elapsedRealtime())
        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut)
        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.ReadyBound)
        ShizukuRecorderHealth.onBindOutcome(ShizukuBind.BindTimedOut)
        assertEquals(ReadinessNotice.STARTING, noticeNow())
    }

    @Test
    fun `Shizuku's own death never counts as the phone killing the recorder, in either order`() {
        ShizukuRecorderHealth.onConnected(0)
        ShizukuRecorderHealth.onRecorderDied(1_000)
        ShizukuRecorderHealth.onShizukuDied(1_500) // the recorder's death arrived first
        ShizukuRecorderHealth.onConnected(10_000)
        ShizukuRecorderHealth.onShizukuDied(11_000) // Shizuku's death arrived first
        ShizukuRecorderHealth.onRecorderDied(11_200)

        assertEquals(0, ShizukuRecorderHealth.counts().deathsAfterBind)
    }

    @Test
    fun `our recorder dying twice while Shizuku runs is KILLED`() {
        ShizukuStatusCache.record(ShizukuStatus.READY, SystemClock.elapsedRealtime())
        ShizukuRecorderHealth.onConnected(0)
        ShizukuRecorderHealth.onRecorderDied(1_000)
        ShizukuRecorderHealth.onConnected(2_000)
        ShizukuRecorderHealth.onRecorderDied(3_000)

        assertEquals(ReadinessNotice.SHIZUKU_KILLED, noticeNow())
    }

    // ---- L6: the round-1 rules, each with a RED by mutation ----

    @Test
    fun `deviation 1, a reconnect between two quick deaths keeps the first, so KILLED is reachable`() {
        ShizukuStatusCache.record(ShizukuStatus.READY, SystemClock.elapsedRealtime())
        ShizukuRecorderHealth.onConnected(0)
        ShizukuRecorderHealth.onRecorderDied(60_000)
        ShizukuRecorderHealth.onConnected(120_000)
        ShizukuRecorderHealth.onRecorderDied(180_000)

        assertEquals(2, ShizukuRecorderHealth.counts().deathsAfterBind)
        assertEquals(ReadinessNotice.SHIZUKU_KILLED, noticeNow())
    }

    @Test
    fun `stale rows, a reading exactly FRESH_MS old is fresh and one ms older is unknown`() {
        ShizukuStatusCache.record(ShizukuStatus.NOT_RUNNING, 10_000)
        assertNotNull(ShizukuStatusCache.fresh(10_000 + ShizukuStatusCache.FRESH_MS))
        assertNull(ShizukuStatusCache.fresh(10_001 + ShizukuStatusCache.FRESH_MS))
    }

    @Test
    fun `stale rows, a reading from after now (clock moved back) is unknown`() {
        ShizukuStatusCache.record(ShizukuStatus.NOT_RUNNING, 50_000)
        assertNull(ShizukuStatusCache.fresh(40_000))
    }

    @Test
    fun `stale rows, an older reading never replaces a newer one`() {
        ShizukuStatusCache.record(ShizukuStatus.NOT_RUNNING, 20_000)
        ShizukuStatusCache.record(ShizukuStatus.READY, 10_000)
        assertEquals(ShizukuStatus.NOT_RUNNING, ShizukuStatusCache.fresh(20_000))
    }
}
