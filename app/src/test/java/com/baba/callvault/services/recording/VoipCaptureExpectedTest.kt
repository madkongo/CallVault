/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #562, M1: the arm for ONE recorder. A replay (or a slow live arm) for a recorder that is no longer the held one must never launch a recorder,
 * never arm the newer one on the older one's behalf, and never touch the older one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipCaptureExpectedTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private val expected = mockk<IRecorderService>(relaxed = true)
    private val newer = mockk<IRecorderService>(relaxed = true)

    @Before fun setUp() {
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setVoipRecordingEnabled(true)
        mockkObject(RecorderConnection, RecorderBackend)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns true
        every { expected.asBinder() } returns mockk(relaxed = true)
        every { newer.asBinder() } returns mockk(relaxed = true)
        every { expected.armVoipCapture() } returns true
        every { newer.armVoipCapture() } returns true
    }

    @After fun tearDown() { unmockkObject(RecorderConnection, RecorderBackend, com.baba.callvault.system.diagnostics.CallEndLog) }

    @Test fun `the held recorder is armed, and without launching anything`() {
        every { RecorderConnection.service } returns expected
        assertTrue(VoipCaptureController.sync(app, expected))
        verify(exactly = 1) { expected.armVoipCapture() }
    }

    @Test fun `a recorder that is no longer the held one is neither launched for nor armed, and the newer one is left to its own delivery`() {
        every { RecorderConnection.service } returns newer
        assertFalse(VoipCaptureController.sync(app, expected))
        verify(exactly = 0) { RecorderBackend.ensureRunning(any(), any(), any()) }
        verify(exactly = 0) { expected.armVoipCapture() }
        verify(exactly = 0) { newer.armVoipCapture() }
    }

    @Test fun `with no recorder held nothing is launched for a replay`() {
        every { RecorderConnection.service } returns null
        assertFalse(VoipCaptureController.sync(app, expected))
        verify(exactly = 0) { RecorderBackend.ensureRunning(any(), any(), any()) }
        verify(exactly = 0) { expected.armVoipCapture() }
    }

    @Test fun `a recorder replaced while the start-up check ran is not armed either`() {
        var reads = 0
        every { RecorderConnection.service } answers { if (reads++ == 0) expected else newer }
        every { RecorderBackend.ensureRunning(any(), any(), any()) } answers { reads = 1; true }
        assertFalse(VoipCaptureController.sync(app, expected))
        verify(exactly = 0) { expected.armVoipCapture() }
        verify(exactly = 0) { newer.armVoipCapture() }
    }

    @Test fun `for Wi-Fi calls alone a replaced recorder is not armed`() {
        prefs.setVoipRecordingEnabled(false)
        prefs.setCarrierRecordingEnabled(true)
        prefs.setWifiBothSidesEnabled(true)
        every { RecorderConnection.service } returns newer
        assertFalse(VoipCaptureController.sync(app, expected))
        verify(exactly = 0) { expected.armVoipCapture() }
        verify(exactly = 0) { newer.armVoipCapture() }
    }

    @Test fun `a sync that names no recorder keeps today's behaviour and arms the held one`() {
        every { RecorderConnection.service } returns newer
        assertTrue(VoipCaptureController.sync(app))
        verify(exactly = 1) { newer.armVoipCapture() }
    }

    @Test fun `for Wi-Fi calls alone a replay during a carrier call arms nothing, and the arm is made for the held recorder when the call is over`() {
        prefs.setVoipRecordingEnabled(false)
        prefs.setCarrierRecordingEnabled(true)
        prefs.setWifiBothSidesEnabled(true)
        every { RecorderConnection.service } returns expected
        var up = true
        VoipCaptureController.callUp = { up }
        try {
            assertFalse(VoipCaptureController.sync(app, expected))
            verify(exactly = 0) { expected.armVoipCapture() }
            up = false
            VoipCaptureController.resumeDeferred(app)
            verify(exactly = 1) { expected.armVoipCapture() }
        } finally { VoipCaptureController.callUp = { c -> VoipTelephonyGate.managedCallInProgress(c) } }
    }

    // BabApps #562 round 2: a report must tell a recorder that died from one that was replaced.
    private fun skipTold(): String {
        mockkObject(com.baba.callvault.system.diagnostics.CallEndLog)
        val lines = mutableListOf<com.baba.callvault.utils.safelog.SafeLine>()
        every { com.baba.callvault.system.diagnostics.CallEndLog.record(any(), capture(lines)) } returns Unit
        assertFalse(VoipCaptureController.sync(app, expected))
        return lines.joinToString { it.render() }
    }

    @Test fun `a skip says GONE when no recorder is held and REPLACED when another one is`() {
        every { RecorderConnection.service } returns null
        assertTrue(skipTold().contains("GONE"))
        every { RecorderConnection.service } returns newer
        assertTrue(skipTold().contains("REPLACED"))
    }

    // BabApps #562 round 3, F1: the arm is now the first transaction on a fresh binder, so the recorder may still be checking who we are. Its
    // "identity check timed out" is asked once more, as the host pid read does; a missed arm would be lost for the recorder's whole life.
    private fun timesOutOnce(svc: IRecorderService) {
        var calls = 0
        every { svc.armVoipCapture() } answers {
            if (calls++ == 0) throw SecurityException(com.baba.callvault.server.RecorderClientPolicy.TIMED_OUT_MESSAGE) else true
        }
    }

    @Test fun `an arm answered with an identity timeout is asked once more and arms`() {
        every { RecorderConnection.service } returns expected
        timesOutOnce(expected)
        assertTrue(VoipCaptureController.sync(app, expected))
        verify(exactly = 2) { expected.armVoipCapture() }
    }

    @Test fun `for Wi-Fi calls alone an arm answered with an identity timeout is asked once more and arms`() {
        prefs.setVoipRecordingEnabled(false)
        prefs.setCarrierRecordingEnabled(true)
        prefs.setWifiBothSidesEnabled(true)
        every { RecorderConnection.service } returns expected
        timesOutOnce(expected)
        VoipCaptureController.callUp = { false }
        try {
            assertTrue(VoipCaptureController.sync(app, expected))
        } finally { VoipCaptureController.callUp = { c -> VoipTelephonyGate.managedCallInProgress(c) } }
        verify(exactly = 2) { expected.armVoipCapture() }
    }

    @Test fun `an arm refused for who we are is not asked again`() {
        every { RecorderConnection.service } returns expected
        every { expected.armVoipCapture() } throws SecurityException(com.baba.callvault.server.RecorderClientPolicy.REFUSED_MESSAGE)
        mockkObject(com.baba.callvault.system.diagnostics.CallEndLog)
        val lines = mutableListOf<com.baba.callvault.utils.safelog.SafeLine>()
        every { com.baba.callvault.system.diagnostics.CallEndLog.record(any(), capture(lines)) } returns Unit
        assertFalse(VoipCaptureController.sync(app, expected))
        verify(exactly = 1) { expected.armVoipCapture() }
        // Why it failed reaches the always-on log, not only that it did.
        assertTrue(lines.toString(), lines.any { it.template == com.baba.callvault.utils.safelog.templates.CallEndLines.VOIP_ARM_FAILED })
    }
}
