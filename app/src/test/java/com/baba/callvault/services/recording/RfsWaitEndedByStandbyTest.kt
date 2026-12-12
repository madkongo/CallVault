/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.server.RecorderBackend
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * G06-B2 r3, R2-L1, through the REAL phone-call service and engine: a start waiting for the recorder that the next call's STANDBY
 * ends still tells its own "not recorded" (Q25), and the next call keeps its standby. No capture of any kind follows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RfsWaitEndedByStandbyTest {

    private val app: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(app).setVoipRecordingEnabled(false)
        DebugFaults.readForTest = { "carrier_call_state=offhook" }
        mockkObject(RecorderBackend)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns false
        mockkObject(AdbShell)
        every { AdbShell.ensureConnected(any()) } returns false
    }

    @After
    fun tearDown() {
        RecordingForegroundService.testEvents = null
        DebugFaults.readForTest = null
        unmockkAll()
    }

    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    /**
     * R3-M1: waits on the EVENT, never on time. The start runs on the service's IO thread; the main looper is drained between
     * bounded latch waits (the bound only ends a hang; nothing is asserted on it).
     */
    private fun await(latch: CountDownLatch) {
        repeat(MAX_DRAINS) {
            shadowOf(Looper.getMainLooper()).idle()
            if (latch.await(DRAIN_SLICE_MS, TimeUnit.MILLISECONDS)) return
        }
    }

    private fun scenario(stopAfterStandby: Boolean) {
        val entered = CountDownLatch(1)
        val noticed = CountDownLatch(1)
        RecordingForegroundService.testEvents = { e ->
            if (e == RecordingForegroundService.TEST_EVENT_WAIT_ENTERED) entered.countDown()
            if (e == RecordingForegroundService.TEST_EVENT_ENDED_NOTICE) noticed.countDown()
        }
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        val cls = RecordingForegroundService::class.java
        val callA = RecordingMetadata("+15555550123", RecordingDirection.INCOMING)
        val callB = RecordingMetadata("+15555550999", RecordingDirection.INCOMING)
        service.onStartCommand(Intent(app, cls).apply {
            action = RecordingForegroundService.ACTION_START_RECORDING
            putExtra(RecordingMetadata.EXTRA_METADATA, callA)
        }, 0, 1)
        await(entered)
        assertEquals("the start is waiting for the recorder", 0L, entered.count)
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.cancelAll() // each run asserts its own notice (the error notice is tagged by its text, so a rerun replaces it)
        service.onStartCommand(Intent(app, cls).apply {
            action = RecordingForegroundService.ACTION_STANDBY
            putExtra(RecordingMetadata.EXTRA_METADATA, callB)
        }, 0, 2)
        if (stopAfterStandby) {
            // R3-L1: a STOP right after B's STANDBY (A or B hanging up) must not cost A its notice.
            service.onStartCommand(Intent(app, cls).apply { action = RecordingForegroundService.ACTION_STOP_RECORDING }, 0, 3)
        }
        await(noticed)
        assertEquals("A's notice was posted", 0L, noticed.count)
        val expected = app.getString(com.baba.callvault.R.string.recording_error_start_failed)
        val texts = shadowOf(nm).allNotifications.map { n ->
            listOf(android.app.Notification.EXTRA_TEXT, android.app.Notification.EXTRA_BIG_TEXT)
                .joinToString(" ") { n.extras.getCharSequence(it)?.toString().orEmpty() }
        }
        assertTrue("A's not-recorded notice is up: $texts", texts.any { it.contains(expected) })
        assertTrue(log(), log().contains("ended by the next call's STANDBY while waiting; its not-recorded notice is shown"))
        if (!stopAfterStandby) {
            val st = cls.getDeclaredField("currentState").apply { isAccessible = true }.get(service)
            assertTrue("the next call's standby stays: $st", st is RecordingServiceState.Standby && st.metadata == callB)
        }
    }

    @Test
    fun `the waiting call's not-recorded notice is shown and the next call keeps its standby`() = scenario(stopAfterStandby = false)

    @Test
    fun `R3-L1 - a STOP right after the next call's STANDBY does not cost the waiting call its notice`() = scenario(stopAfterStandby = true)

    @Test
    fun `R3-M1 - ten consecutive runs in one JVM are all green`() {
        repeat(10) { scenario(stopAfterStandby = it % 2 == 1) }
    }

    private companion object {
        const val DRAIN_SLICE_MS = 50L
        const val MAX_DRAINS = 600
    }
}
