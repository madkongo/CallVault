/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.system.health

import android.app.Application
import android.app.NotificationManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.ShizukuLifecycleWatcher
import com.baba.callvault.server.ShizukuRecorderHealth
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.server.ShizukuStatusCache
import com.baba.callvault.services.recording.CauseHint
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.services.recording.DownSource
import com.baba.callvault.services.recording.ShizukuDownDiagnosis
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** G07-B §3.1 (N2-072): the boot, held-back boot and Shizuku surfaces post the one diagnosis's words, and each post is logged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WarnRecorderDownNowTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val id = 4716

    private fun text() = shadowOf(manager).getNotification(id)?.extras?.getCharSequence("android.text")?.toString()
    private fun title() = shadowOf(manager).getNotification(id)?.extras?.getCharSequence("android.title")?.toString()
    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        manager.cancelAll()
        clean()
        java.io.File(app.filesDir, "usb_debugging_events.txt").delete()
        prefs.setRecordingState(RecordingState.ACTIVE)
    }

    @After
    fun tearDown() {
        unmockkAll()
        com.baba.callvault.server.ShizukuStatusRead.forgetForTest()
        clean()
    }

    private fun clean() {
        com.baba.callvault.services.recording.RecorderDownState.alerted = false
        ShizukuStatusCache.resetForTest()
        ShizukuRecorderHealth.reset()
        ShizukuDownDiagnosis.resetForTest()
        DaemonKeepAliveService.stuckRecovery.reset()
        DaemonKeepAliveService.shizukuRecovery.reset()
    }

    @Test
    fun `recording switched off posts nothing and the line says so`() {
        prefs.setRecordingState(RecordingState.STOPPED)

        val shown = SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT)

        assertEquals(false, shown)
        assertNull(shadowOf(manager).getNotification(id))
        assertTrue(log(), log().contains("recorder-down alert SHOWN source=BOOT cause=") && log().contains("posted=false (recording switched off)"))
    }

    @Test
    fun `no named cause gets the generic sentence that is true for every cause, in every mode`() {
        for (mode in listOf(PrivilegedMode.SHIZUKU, PrivilegedMode.STANDALONE)) {
            prefs.setPrivilegedMode(mode)
            manager.cancelAll()
            mockkObject(com.baba.callvault.services.recording.ReadinessNoticeText)
            every { com.baba.callvault.services.recording.ReadinessNoticeText.current(any(), any(), any()) } returns
                com.baba.callvault.services.recording.ReadinessNotice.STARTING

            SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT)

            assertEquals(app.getString(R.string.notif_health_down_title), title())
            assertEquals(mode.name, app.getString(R.string.notif_health_down_generic_text), text())
            unmockkAll()
        }
    }

    @Test
    fun `a named Shizuku cause posts its own words and the line names source and cause`() {
        prefs.setPrivilegedMode(PrivilegedMode.SHIZUKU)
        ShizukuStatusCache.record(ShizukuStatus.NO_PERMISSION, SystemClock.elapsedRealtime())

        val shown = SilentFailureNotifier.warnRecorderDownNow(app, DownSource.BOOT_HELD)

        assertEquals(true, shown)
        assertEquals(app.getString(R.string.notif_readiness_shizuku_no_permission_text), text())
        assertTrue(log(), log().contains("recorder-down alert SHOWN source=BOOT_HELD cause=SHIZUKU_NO_PERMISSION posted=true"))
    }

    @Test
    fun `the died hint wins over a cached READY`() {
        prefs.setPrivilegedMode(PrivilegedMode.SHIZUKU)
        ShizukuStatusCache.record(ShizukuStatus.READY, SystemClock.elapsedRealtime())

        SilentFailureNotifier.warnRecorderDownNow(app, DownSource.SHIZUKU_DIED, CauseHint.SHIZUKU_DIED)

        assertEquals(app.getString(R.string.notif_health_recorder_text_shizuku), text())
    }

    @Test
    fun `Shizuku dying posts the not-running cause through the watcher and caches it`() {
        prefs.setPrivilegedMode(PrivilegedMode.SHIZUKU)
        ShizukuStatusCache.record(ShizukuStatus.READY, SystemClock.elapsedRealtime())
        mockkObject(com.baba.callvault.integrations.adb.AdbShell)
        val revived = CountDownLatch(1)
        every { com.baba.callvault.integrations.adb.AdbShell.reviveAdbdIfStopped(any(), any(), any()) } answers { revived.countDown(); com.baba.callvault.integrations.adb.AdbdRevival.NOTHING }

        ShizukuLifecycleWatcher::class.java.getDeclaredMethod("onDead", android.content.Context::class.java)
            .apply { isAccessible = true }
            .invoke(ShizukuLifecycleWatcher, app)
        assertTrue(revived.await(10, TimeUnit.SECONDS))

        assertEquals(ShizukuStatus.NOT_RUNNING, ShizukuStatusCache.fresh(SystemClock.elapsedRealtime()))
        assertEquals(app.getString(R.string.notif_health_recorder_text_shizuku), text())
        assertTrue(log(), log().contains("recorder-down alert SHOWN source=SHIZUKU_DIED cause=SHIZUKU_NOT_RUNNING posted=true"))
        assertTrue(log(), log().contains("shizuku cause: SHIZUKU_NOT_RUNNING"))
    }

    @Test
    fun `Shizuku back without a recorder posts the bind cause read on that thread`() {
        prefs.setPrivilegedMode(PrivilegedMode.SHIZUKU)
        mockkObject(RecorderBackend)
        com.baba.callvault.server.ShizukuStatusRead.reader = { ShizukuStatus.READY }
        val asked = CountDownLatch(1)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } answers {
            repeat(2) { ShizukuRecorderHealth.onBindOutcome(com.baba.callvault.server.ShizukuBind.BindTimedOut) }
            asked.countDown(); false
        }

        ShizukuLifecycleWatcher::class.java.getDeclaredMethod("onReceived", android.content.Context::class.java)
            .apply { isAccessible = true }
            .invoke(ShizukuLifecycleWatcher, app)
        assertTrue(asked.await(10, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!log().contains("source=SHIZUKU_NO_BIND") && System.nanoTime() < deadline) Thread.sleep(20)

        assertEquals(app.getString(R.string.notif_readiness_shizuku_no_bind_text), text())
        assertTrue(log(), log().contains("recorder-down alert SHOWN source=SHIZUKU_NO_BIND cause=SHIZUKU_NO_BIND posted=true"))
    }
}
