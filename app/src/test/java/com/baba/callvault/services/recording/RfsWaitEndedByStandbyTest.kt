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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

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
        DebugFaults.readForTest = null
        unmockkAll()
    }

    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    private fun until(what: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!what() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `the waiting call's not-recorded notice is shown and the next call keeps its standby`() {
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        val cls = RecordingForegroundService::class.java
        val waitSerial = cls.getDeclaredField("carrierWaitSerial").apply { isAccessible = true }
        val callA = RecordingMetadata("+15555550123", RecordingDirection.INCOMING)
        val callB = RecordingMetadata("+15555550999", RecordingDirection.INCOMING)
        service.onStartCommand(Intent(app, cls).apply {
            action = RecordingForegroundService.ACTION_START_RECORDING
            putExtra(RecordingMetadata.EXTRA_METADATA, callA)
        }, 0, 1)
        until { waitSerial.getLong(service) != 0L }
        assertTrue("the start is waiting for the recorder", waitSerial.getLong(service) != 0L)
        val nm = app.getSystemService(NotificationManager::class.java)
        val before = shadowOf(nm).allNotifications.size
        service.onStartCommand(Intent(app, cls).apply {
            action = RecordingForegroundService.ACTION_STANDBY
            putExtra(RecordingMetadata.EXTRA_METADATA, callB)
        }, 0, 2)
        until { log().contains("ended by the next call's STANDBY while waiting; its not-recorded notice is shown") }
        assertTrue(log(), log().contains("ended by the next call's STANDBY while waiting; its not-recorded notice is shown"))
        assertTrue("an error notice was added", shadowOf(nm).allNotifications.size > before)
        val st = cls.getDeclaredField("currentState").apply { isAccessible = true }.get(service)
        assertTrue("the next call's standby stays: $st", st is RecordingServiceState.Standby && st.metadata == callB)
    }
}
