/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.RecordingPolicy.AppCallAtStart
import com.baba.callvault.services.recording.VoipArmState.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #469 (Q34): the phone-call service stood down for an app call on the audio mode alone, while no app-call detector was
 * running, and a WhatsApp call was recorded by nobody. The start now stands down only on a proven receiver; otherwise it hands off.
 * The WIDE read ([RecordingPolicy.appCallLooksActive]) is kept for the late-start gate.
 */
class AppCallAtStartTest {

    private fun decide(
        voipEnabled: Boolean = true,
        recording: Boolean = false,
        carrierCallUp: Boolean = false,
        mode: Boolean = true,
        arm: Phase = Phase.IDLE,
    ) = RecordingPolicy.appCallAtStart(voipEnabled, recording, carrierCallUp, mode, arm)

    @Test
    fun `469 the app-call mode with no recorder and no armed detector hands off instead of standing down`() {
        assertEquals(AppCallAtStart.HAND_OFF, decide(arm = Phase.IDLE))
    }

    @Test
    fun `a recording app call is a proven receiver`() {
        assertEquals(AppCallAtStart.STAND_DOWN, decide(recording = true))
    }

    @Test
    fun `an armed detector is a proven receiver`() {
        assertEquals(AppCallAtStart.STAND_DOWN, decide(arm = Phase.ARMED))
    }

    @Test
    fun `a detector that excluded the call by the user's rule is a proven receiver`() {
        assertEquals(AppCallAtStart.STAND_DOWN, decide(arm = Phase.EXCLUDED_BY_RULE))
    }

    @Test
    fun `app calls off keeps today's behaviour, a phone-call recording`() {
        assertEquals(AppCallAtStart.CARRIER, decide(voipEnabled = false, mode = true, arm = Phase.IDLE))
        assertEquals(AppCallAtStart.CARRIER, decide(voipEnabled = false, recording = true, arm = Phase.ARMED))
    }

    @Test
    fun `a managed carrier call is recorded whatever the app-call side holds`() {
        assertEquals(AppCallAtStart.CARRIER, decide(carrierCallUp = true, recording = true, arm = Phase.ARMED))
    }

    @Test
    fun `no app-call mode and nothing recording is a plain phone call`() {
        assertEquals(AppCallAtStart.CARRIER, decide(mode = false, arm = Phase.ARMED))
    }

    @Test
    fun `the wide read still says app call for the late-start gate when the narrow one would hand off`() {
        // C1: narrowing the start must not open the late carrier start on an app call.
        assertTrue(RecordingPolicy.appCallLooksActive(voipEnabled = true, voipRecording = false, carrierCallUp = false, modeIsInCommunication = true))
        assertEquals(false, RecordingPolicy.standsDownAtStart(voipEnabled = true, voipRecording = false, carrierCallUp = false, armPhase = Phase.IDLE))
    }
}
