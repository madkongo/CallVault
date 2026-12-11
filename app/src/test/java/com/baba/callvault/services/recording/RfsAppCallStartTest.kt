/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BabApps #469 and R31-M1 through the REAL phone-call service: a START that looks like an app call with no app-call recorder is
 * handed off, never recorded here; a proven receiver stands it down; a STANDBY during a carrier wait never overwrites Starting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RfsAppCallStartTest {

    private val app: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        VoipArmState.resetForTest()
        AppPreferences(app).setRecordingState(RecordingState.ACTIVE)
        AppPreferences(app).setVoipRecordingEnabled(true)
        AppPreferences(app).setVoipAutoStartEnabled(true)
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_COMMUNICATION
        mockkObject(VoipTelephonyGate)
        every { VoipTelephonyGate.managedCallInProgress(any()) } returns false
        every { VoipTelephonyGate.managedCallOrNull(any()) } returns false
        // The keep-alive start is accepted (a real phone in the foreground); with no detector in this test it never arms.
        mockkObject(DaemonKeepAliveService.Companion)
        every { DaemonKeepAliveService.startOnce(any(), any(), any(), any()) } returns true
    }

    @After
    fun tearDown() {
        unmockkAll()
        VoipArmState.resetForTest()
    }

    private fun start(service: RecordingForegroundService) {
        val intent = Intent(app, RecordingForegroundService::class.java).apply {
            action = RecordingForegroundService.ACTION_START_RECORDING
            putExtra(RecordingMetadata.EXTRA_METADATA, RecordingMetadata("+15555550123", RecordingDirection.INCOMING))
        }
        service.onStartCommand(intent, 0, 1)
    }

    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    /** Bounded wait for the hand-off's IO coroutine (3 s of the fake clock by design) to write [line]. */
    private fun awaitLog(line: String) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!log().contains(line) && System.nanoTime() < deadline) {
            // Robolectric's elapsedRealtime only moves when told: move it with the hand-off's own 100 ms turns.
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun state(service: RecordingForegroundService): Any? =
        RecordingForegroundService::class.java.getDeclaredField("currentState").apply { isAccessible = true }.get(service)

    @Test
    fun `469 cold process - the START is handed off, never recorded here, and the miss is left to the call-end decision`() {
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        start(service)
        assertFalse("never a phone-call capture of an app call", state(service) is RecordingServiceState.Starting)
        awaitLog("#469 hand-off not proven")
        assertTrue(log().contains("#469 start: looks like an app call; hand off"))
        assertTrue(log(), log().contains("#469 hand-off not proven: the app-call detector did not start; no phone-call capture of an app call"))
        // G06-B1 r2-4c: whether the user is told is decided when the call ends (AppCallMissWatch, tested there), not here.
        assertTrue(log(), log().contains("whether the user is told is decided when the call ends"))
    }

    @Test
    fun `469 the detector arming during the hand-off is the proof - stand down, no notice`() {
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        start(service)
        VoipArmState.onArmed(1L)
        awaitLog("#469 handed to VoIP recorder")
        assertTrue(log().contains("#469 handed to VoIP recorder (armed after"))
        assertFalse(state(service) is RecordingServiceState.Starting)
    }

    @Test
    fun `469 an armed detector before the START stands it down at once`() {
        VoipArmState.onArmed(1L)
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        start(service)
        // G06-B1: the start line is written off the main thread.
        awaitLog("#469 start: looks like an app call; stand down")
        assertTrue(log(), log().contains("#469 start: looks like an app call; stand down"))
        assertFalse(state(service) is RecordingServiceState.Starting)
    }

    private fun serials(service: RecordingForegroundService) =
        RecordingForegroundService::class.java.getDeclaredField("serials").apply { isAccessible = true }.get(service) as com.baba.callvault.server.CallStartSerials

    @Test
    fun `R31-M1 and general M3 - a STANDBY during a carrier wait ends the waiting start and is applied, so the new call keeps its Record notice`() {
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        val cls = RecordingForegroundService::class.java
        val callA = RecordingMetadata("+15555550123", RecordingDirection.INCOMING)
        val callB = RecordingMetadata("+15555550999", RecordingDirection.INCOMING)
        val waiting = serials(service).onAcceptedStart(0)
        cls.getDeclaredField("carrierWaitSerial").apply { isAccessible = true }.setLong(service, waiting.serial)
        cls.getDeclaredField("currentState").apply { isAccessible = true }.set(service, RecordingServiceState.Starting(callA))
        service.onStartCommand(Intent(app, cls).apply {
            action = RecordingForegroundService.ACTION_STANDBY
            putExtra(RecordingMetadata.EXTRA_METADATA, callB)
        }, 0, 2)
        assertEquals("the waiting start ends at its next turn", "a new call was announced", waiting.endReason())
        assertFalse("its shared clean-up (notice, Standby, service stop) is skipped", serials(service).isCurrent(waiting.serial))
        val st = state(service)
        assertTrue("the new call's standby is applied", st is RecordingServiceState.Standby && st.metadata == callB)
    }

    // ---- General M5 / brief C1: RFS's real late-start gate ----

    private fun gate(service: RecordingForegroundService): String? =
        RecordingForegroundService::class.java.getDeclaredMethod("lateStartGate").apply { isAccessible = true }.invoke(service)
            .let { it as CarrierRecorderWait.GateBlock? }?.let { com.baba.callvault.system.diagnostics.CallWords.word(it.word).render() }

    @Test
    fun `C1 - a WhatsApp call (app calls on, app-call mode, no managed call) never gets a carrier late start`() {
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        assertEquals("it looks like an app call", gate(service))
    }

    @Test
    fun `R31-L2 - app calls off and Telecom reporting no managed call - no carrier late start`() {
        AppPreferences(app).setVoipRecordingEnabled(false)
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        assertEquals("Telecom does not report a phone call", gate(service))
    }

    @Test
    fun `a managed phone call with no app call - the gate is open`() {
        every { VoipTelephonyGate.managedCallInProgress(any()) } returns true
        every { VoipTelephonyGate.managedCallOrNull(any()) } returns true
        app.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_CALL
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        assertEquals(null, gate(service))
    }
}
