/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import android.Manifest
import android.app.Notification
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import com.baba.callvault.services.recording.SharedStatusNotice
import com.baba.callvault.services.recording.VoipArmState
import org.robolectric.Shadows.shadowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-D2 r2 general M3 through the REAL reader: the detector's held app call is read into the phase. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallPhaseReaderLiveTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After fun reset() {
        VoipArmState.resetForTest()
        SharedStatusNotice.resetForTest()
        com.baba.callvault.services.call.CallSessionManager.resetOffhookForTest()
    }

    private fun ringCarrierCall() {
        shadowOf(app.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_RINGING)
        shadowOf(app.getSystemService(TelecomManager::class.java)).setIsInCall(true)
    }

    // ---- G04-D2 fix r1: the carrier recording notice is claimed at the RING (Standby); it must not read as an answer ----
    @Test fun `a Standby carrier notice claimed at the ring, without the phone permission, is not an answered call`() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        SharedStatusNotice.claim(SharedStatusNotice.Owner.CARRIER, Notification())
        assertEquals(CallPhase.Phase.NONE, CallPhaseReader.read(app).phase)
    }

    @Test fun `a carrier call that is live-recording, without the phone permission, is answered`() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        SharedStatusNotice.claim(SharedStatusNotice.Owner.CARRIER, Notification())
        SharedStatusNotice.setLive(SharedStatusNotice.Owner.CARRIER, SharedStatusNotice.Live.RECORDING)
        assertEquals(CallPhase.Phase.ANSWERED, CallPhaseReader.read(app).phase)
    }

    @Test fun `a PAUSED carrier recording, without the phone permission, is answered`() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        SharedStatusNotice.setLive(SharedStatusNotice.Owner.CARRIER, SharedStatusNotice.Live.PAUSED)
        assertEquals(CallPhase.Phase.ANSWERED, CallPhaseReader.read(app).phase)
    }

    @Test fun `call waiting through the real reader reads ANSWERED with the audio mode NORMAL, and a plain ring after IDLE reads RINGING`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        val sessions = com.baba.callvault.services.call.CallSessionManager.getInstance(app)
        sessions.handlePhoneState(TelephonyManager.EXTRA_STATE_OFFHOOK, null)
        ringCarrierCall() // the waiting call: telephony reports RINGING on top of the live call
        assertEquals(CallPhase.Phase.ANSWERED, CallPhaseReader.read(app).phase)
        sessions.handlePhoneState(TelephonyManager.EXTRA_STATE_IDLE, null)
        assertEquals(CallPhase.Phase.RINGING, CallPhaseReader.read(app).phase)
    }

    @Test fun `a plain carrier ring with the Standby notice held reads RINGING`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        ringCarrierCall()
        SharedStatusNotice.claim(SharedStatusNotice.Owner.CARRIER, Notification())
        assertEquals(CallPhase.Phase.RINGING, CallPhaseReader.read(app).phase)
    }

    @Test fun `a carrier call that went OFFHOOK reads ANSWERED`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        shadowOf(app.getSystemService(TelephonyManager::class.java)).setCallState(TelephonyManager.CALL_STATE_OFFHOOK)
        assertEquals(CallPhase.Phase.ANSWERED, CallPhaseReader.read(app).phase)
    }

    @Test fun `a call the detector holds is ANSWERED although the audio mode is normal`() {
        VoipArmState.onArmed(callDetectedAtMs = 1_000L)
        assertEquals(CallPhase.Phase.ANSWERED, CallPhaseReader.read(app).phase)
    }

    @Test fun `with no held call the same device reads NONE`() {
        assertEquals(CallPhase.Phase.NONE, CallPhaseReader.read(app).phase)
    }
}
