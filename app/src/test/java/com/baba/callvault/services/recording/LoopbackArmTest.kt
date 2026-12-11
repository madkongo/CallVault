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
import com.baba.callvault.services.recording.LoopbackArmPolicy.Why
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-D3 r3, D3-1 (BabApps #393): the loopback policy is armed whenever carrier recording is on and the phone can (the capability check), at the points
 * that already arm (the sync), independent of app calls, and the user's opt-out disarms it. Pure rule first, then the real [VoipCaptureController.sync] on the
 * real preferences against a recorder that records what it was asked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LoopbackArmTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(app)
    private val svc = mockk<IRecorderService>(relaxed = true)

    @Before fun setUp() {
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setVoipRecordingEnabled(false)
        prefs.setCarrierRecordingEnabled(true)
        prefs.setWifiBothSidesEnabled(true)
        mockkObject(RecorderConnection, RecorderBackend)
        every { RecorderConnection.service } returns svc
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns true
        every { svc.armVoipCapture() } returns true
    }

    @After fun tearDown() { unmockkObject(RecorderConnection, RecorderBackend) }

    @Test fun `the rule wants the policy for app calls, or for carrier recording with the gate, the capability and no opt-out`() {
        fun d(app: Boolean = false, carrier: Boolean = true, both: Boolean = true, gate: Boolean = true, cap: Boolean = true) = LoopbackArmPolicy.decide(app, carrier, both, gate, cap)
        assertEquals(Why.WIFI_BOTH_SIDES, d().why); assertTrue(d().wanted)
        assertEquals(Why.APP_CALLS, d(app = true, carrier = false, both = false, gate = false, cap = false).why)
        assertEquals(Why.GATE_OFF, d(gate = false).why)
        assertEquals(Why.CARRIER_OFF, d(carrier = false).why)
        assertEquals(Why.UNSUPPORTED, d(cap = false).why)
        assertEquals(Why.USER_OFF, d(both = false).why)
        listOf(d(gate = false), d(carrier = false), d(cap = false), d(both = false)).forEach { assertFalse(it.wanted) }
    }

    @Test fun `with app calls off, carrier recording on and the opt-out unused, sync arms the policy`() {
        assertTrue(VoipCaptureController.sync(app))
        verify(exactly = 1) { svc.armVoipCapture() }
        verify(exactly = 0) { svc.disarmVoipCapture() }
    }

    @Test fun `the opt-out makes sync disarm instead of arm`() {
        prefs.setWifiBothSidesEnabled(false)
        assertFalse(VoipCaptureController.sync(app))
        verify(exactly = 0) { svc.armVoipCapture() }
        verify(exactly = 1) { svc.disarmVoipCapture() }
    }

    @Test fun `carrier recording off with app calls off disarms, and app calls on arms whatever the opt-out says`() {
        prefs.setCarrierRecordingEnabled(false)
        assertFalse(VoipCaptureController.sync(app))
        verify(exactly = 1) { svc.disarmVoipCapture() }
        prefs.setVoipRecordingEnabled(true); prefs.setWifiBothSidesEnabled(false)
        assertTrue(VoipCaptureController.sync(app))
        verify(exactly = 1) { svc.armVoipCapture() }
    }

    // r5 M1: the arm runs at every recorder bind, and a bind can land inside a live carrier call.
    @Test fun `a bind during a carrier call arms nothing, and the arm is made when the call is over`() {
        var up = true
        VoipCaptureController.callUp = { up }
        try {
            assertFalse(VoipCaptureController.sync(app))
            verify(exactly = 0) { svc.armVoipCapture() }
            up = false
            VoipCaptureController.resumeDeferred(app)
            verify(exactly = 1) { svc.armVoipCapture() }
            VoipCaptureController.resumeDeferred(app)
            verify(exactly = 1) { svc.armVoipCapture() } // nothing is armed twice
        } finally { VoipCaptureController.callUp = { c -> VoipTelephonyGate.managedCallInProgress(c) } }
    }

    @Test fun `a refused arm is false`() {
        every { svc.armVoipCapture() } returns false
        assertFalse(VoipCaptureController.sync(app))
        verify(exactly = 1) { svc.armVoipCapture() }
    }

    @Test fun `for Wi-Fi calls alone the recorder is never launched, and with none connected nothing is armed`() {
        every { RecorderConnection.service } returns null
        assertFalse(VoipCaptureController.sync(app))
        verify(exactly = 0) { RecorderBackend.ensureRunning(any(), any(), any()) }
        verify(exactly = 0) { svc.armVoipCapture() }
    }

    @Test fun `a stopped recording state arms nothing for Wi-Fi calls`() {
        prefs.setRecordingState(com.baba.callvault.data.RecordingState.STOPPED)
        assertFalse(VoipCaptureController.sync(app))
        verify(exactly = 0) { svc.armVoipCapture() }
    }

    @Test fun `app calls keep their own path, which starts the recorder first and arms nothing when it is unreachable`() {
        prefs.setVoipRecordingEnabled(true)
        every { RecorderBackend.ensureRunning(any(), any(), any()) } returns false
        assertFalse(VoipCaptureController.sync(app))
        verify(exactly = 1) { RecorderBackend.ensureRunning(any(), any(), any()) }
        verify(exactly = 0) { svc.armVoipCapture() }
    }

    @Test fun `the setting defaults to on and survives a read back`() {
        val fresh = AppPreferences(app)
        assertTrue(fresh.isWifiBothSidesEnabled())
        fresh.setWifiBothSidesEnabled(false)
        assertFalse(AppPreferences(app).isWifiBothSidesEnabled())
    }

    @Test fun `resync asks nothing while the recorder is down and arms through sync when it is up`() {
        var asked = 0
        assertEquals(null, VoipToggleEffects.resync(app, connected = { false }, arm = { asked++; true }))
        assertEquals(0, asked)
        val job = VoipToggleEffects.resync(app, connected = { true }, arm = { asked++; true })!!
        assertTrue(kotlinx.coroutines.runBlocking { job.await() })
        assertEquals(1, asked)
    }

    @Test fun `turning carrier recording on in Settings arms the policy at once when the recorder is up, through the real view model`() {
        prefs.setCarrierRecordingEnabled(false)
        every { RecorderConnection.isConnected } returns true
        com.baba.callvault.ui.viewmodels.SettingsViewModel(app as android.app.Application).setCarrierRecording(true)
        verify(timeout = 10_000, exactly = 1) { svc.armVoipCapture() }
    }

    @Test fun `the opt-out row's effect saves the choice and disarms through the same sync`() {
        every { RecorderConnection.isConnected } returns true
        VoipToggleEffects.applyWifiBothSides(app, false)
        assertFalse(prefs.isWifiBothSidesEnabled())
        verify(timeout = 10_000, exactly = 1) { svc.disarmVoipCapture() }
        verify(exactly = 0) { svc.armVoipCapture() }
    }
}
