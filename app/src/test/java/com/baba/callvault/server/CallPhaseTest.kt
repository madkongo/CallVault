/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.CallPhase.AudioRead
import com.baba.callvault.server.CallPhase.Basis
import com.baba.callvault.server.CallPhase.Phase
import com.baba.callvault.server.CallPhase.Signals
import com.baba.callvault.server.CallPhase.TelephonyRead
import org.junit.Assert.assertEquals
import org.junit.Test

/** W5 G04-D2 §2.1 with the round-3 fixes M1 (ring only) and M2 (a known-missing permission is not an unknown). */
class CallPhaseTest {

    private val clear = Signals(
        phonePermissionGranted = true, telephony = TelephonyRead.IDLE, telecomInCall = false, audio = AudioRead.NORMAL,
        voipRecording = false, managedCall = false, appRinging = false, appAnsweredFresh = false,
    )

    private fun phase(s: Signals) = CallPhase.read(s).phase

    @Test fun `every signal negative and readable is NONE`() {
        assertEquals(Reading(Phase.NONE, Basis.ALL_CLEAR), CallPhase.read(clear))
    }

    @Test fun `telephony OFFHOOK is answered`() {
        assertEquals(Phase.ANSWERED, phase(clear.copy(telephony = TelephonyRead.OFFHOOK)))
    }

    @Test fun `telephony RINGING alone is ringing`() {
        assertEquals(Phase.RINGING, phase(clear.copy(telephony = TelephonyRead.RINGING, telecomInCall = true)))
    }

    @Test fun `an audio mode of an answered call is answered, ringtone is ringing`() {
        assertEquals(Phase.ANSWERED, phase(clear.copy(audio = AudioRead.CALL)))
        assertEquals(Phase.RINGING, phase(clear.copy(audio = AudioRead.RINGTONE)))
    }

    @Test fun `a VoIP recording running is answered`() {
        assertEquals(Phase.ANSWERED, phase(clear.copy(voipRecording = true)))
    }

    @Test fun `an app ring still up is ringing`() {
        assertEquals(Phase.RINGING, phase(clear.copy(appRinging = true)))
    }

    // ---- M1: the ring-only predicate; an answer within the fresh window is ANSWERED ----
    @Test fun `M1 an app call answered seconds ago, audio mode still normal, is answered not ringing`() {
        assertEquals(Phase.ANSWERED, phase(clear.copy(appAnsweredFresh = true, appRinging = false)))
    }

    @Test fun `M1 answered fresh wins over a ring flag`() {
        assertEquals(Phase.ANSWERED, phase(clear.copy(appAnsweredFresh = true, appRinging = true)))
    }

    @Test fun `a managed call with no app ring is answered, with an app ring it is ringing`() {
        assertEquals(Phase.ANSWERED, phase(clear.copy(managedCall = true)))
        assertEquals(Phase.RINGING, phase(clear.copy(managedCall = true, appRinging = true)))
    }

    @Test fun `telecom in call with no ring signal is answered (an outgoing dial)`() {
        assertEquals(Reading(Phase.ANSWERED, Basis.TELECOM_ONLY), CallPhase.read(clear.copy(telecomInCall = true)))
    }

    @Test fun `an outgoing carrier dial goes OFFHOOK and an outgoing app call goes IN_COMMUNICATION, both answered`() {
        assertEquals(Phase.ANSWERED, phase(clear.copy(telephony = TelephonyRead.OFFHOOK, telecomInCall = true)))
        assertEquals(Phase.ANSWERED, phase(clear.copy(audio = AudioRead.CALL)))
    }

    // ---- unreadable is ANSWERED (permission granted: a read that threw is a real unknown) ----
    @Test fun `with the permission granted an unreadable telephony, telecom or audio mode is answered`() {
        assertEquals(Reading(Phase.ANSWERED, Basis.UNREADABLE), CallPhase.read(clear.copy(telephony = TelephonyRead.UNREAD)))
        assertEquals(Reading(Phase.ANSWERED, Basis.UNREADABLE), CallPhase.read(clear.copy(telecomInCall = null)))
        assertEquals(Reading(Phase.ANSWERED, Basis.UNREADABLE), CallPhase.read(clear.copy(audio = AudioRead.UNREAD)))
    }

    @Test fun `an unreadable read never hides an answer signal`() {
        assertEquals(Basis.ANSWER_SIGNAL, CallPhase.read(clear.copy(telephony = TelephonyRead.UNREAD, voipRecording = true)).basis)
    }

    @Test fun `an unreadable read beats a ring (unknown is answered, never ringing)`() {
        assertEquals(Phase.ANSWERED, phase(clear.copy(telecomInCall = null, appRinging = true)))
    }

    // ---- M2: a KNOWN-missing READ_PHONE_STATE ----
    private val noPerm = clear.copy(phonePermissionGranted = false, telephony = TelephonyRead.UNREAD, telecomInCall = null)

    @Test fun `M2 a VoIP-only phone without the phone permission, all other signals clear, is NONE`() {
        assertEquals(Reading(Phase.NONE, Basis.NO_PHONE_PERMISSION_NONE), CallPhase.read(noPerm))
    }

    @Test fun `M2 without the permission an app-call ring is ringing and an answered one is answered`() {
        assertEquals(Phase.RINGING, phase(noPerm.copy(appRinging = true)))
        assertEquals(Phase.ANSWERED, phase(noPerm.copy(appAnsweredFresh = true)))
        assertEquals(Phase.ANSWERED, phase(noPerm.copy(voipRecording = true)))
    }

    @Test fun `M2 without the permission an outgoing carrier dial still reads answered through the audio mode`() {
        assertEquals(Phase.ANSWERED, phase(noPerm.copy(audio = AudioRead.CALL)))
    }

    @Test fun `M2 without the permission an unreadable audio mode is still answered`() {
        assertEquals(Phase.ANSWERED, phase(noPerm.copy(audio = AudioRead.UNREAD)))
    }

    @Test fun `M2 without the permission a managed call is answered`() {
        assertEquals(Phase.ANSWERED, phase(noPerm.copy(managedCall = true)))
    }

    // ---- r2 general M3 / Kotlin M6: an answered app call that shows no call mode, and a carrier call without the phone permission ----
    @Test fun `an answered NORMAL-mode app call 60 s after the answer reads ANSWERED while the detector holds it`() {
        // LINE-style: audio mode stays NORMAL, the 10 s fresh window is long over, nothing is recording yet.
        val held = clear.copy(appCallHeld = true, appAnsweredFresh = false, appRinging = false, audio = AudioRead.NORMAL, voipRecording = false)
        assertEquals(Reading(Phase.ANSWERED, Basis.ANSWER_SIGNAL), CallPhase.read(held))
        assertEquals(Phase.ANSWERED, phase(noPerm.copy(appCallHeld = true)))
    }

    @Test fun `without the phone permission a held carrier recording notice is an answered call`() {
        assertEquals(Phase.ANSWERED, phase(noPerm.copy(recordingNoticeHeld = true)))
    }

    @Test fun `with the permission granted the telephony state decides, a held notice does not turn a ring into an answer`() {
        assertEquals(Phase.RINGING, phase(clear.copy(telephony = TelephonyRead.RINGING, recordingNoticeHeld = true)))
    }

    @Test fun `no held call and no notice leaves the clear readings unchanged`() {
        assertEquals(Phase.NONE, phase(clear.copy(appCallHeld = false, recordingNoticeHeld = false)))
        assertEquals(Reading(Phase.NONE, Basis.NO_PHONE_PERMISSION_NONE), CallPhase.read(noPerm))
    }

    // ---- G04-D2 fix r1: the emulator post-merge smoke (2026-12-03), a plain carrier ring in a freshly started process ----
    // mCallState=1, telecom state=RINGING (isInCall and isInManagedCall true), audio mode NORMAL, no app call, nothing recording.
    private val carrierRing = clear.copy(telephony = TelephonyRead.RINGING, telecomInCall = true, managedCall = true)

    @Test fun `a plain carrier ring (telephony RINGING, telecom managed call, normal audio) reads RINGING by the ring signal`() {
        assertEquals(Reading(Phase.RINGING, Basis.RING_SIGNAL), CallPhase.read(carrierRing))
    }

    @Test fun `a carrier ring that is heard (RINGTONE audio) with a managed call is ringing`() {
        assertEquals(Phase.RINGING, phase(clear.copy(audio = AudioRead.RINGTONE, managedCall = true, telecomInCall = true)))
    }

    @Test fun `a carrier ring never hides a real answer signal`() {
        assertEquals(Phase.ANSWERED, phase(carrierRing.copy(telephony = TelephonyRead.OFFHOOK)))
        assertEquals(Phase.ANSWERED, phase(carrierRing.copy(audio = AudioRead.CALL)))
        assertEquals(Phase.ANSWERED, phase(carrierRing.copy(voipRecording = true)))
        assertEquals(Phase.ANSWERED, phase(carrierRing.copy(appCallHeld = true)))
        assertEquals(Phase.ANSWERED, phase(carrierRing.copy(appAnsweredFresh = true)))
    }

    @Test fun `a managed call with an unreadable telephony state is still answered`() {
        assertEquals(Phase.ANSWERED, phase(carrierRing.copy(telephony = TelephonyRead.UNREAD)))
    }

    // ---- G04-D2 fix r1b: call waiting with the audio mode not CALL (Kotlin review MEDIUM) ----
    @Test fun `call waiting with a NORMAL audio mode reads ANSWERED when the session saw OFFHOOK and no IDLE`() {
        val waiting = carrierRing.copy(carrierOffhookSeen = true)
        assertEquals(Reading(Phase.ANSWERED, Basis.ANSWER_SIGNAL), CallPhase.read(waiting))
    }

    @Test fun `call waiting with the audio mode still CALL stays answered`() {
        assertEquals(Phase.ANSWERED, phase(carrierRing.copy(audio = AudioRead.CALL)))
    }

    @Test fun `the same ring with no OFFHOOK seen is still a plain ring`() {
        assertEquals(Phase.RINGING, phase(carrierRing.copy(carrierOffhookSeen = false)))
    }

    @Test fun `another app voice-communication playback is answered while a carrier call rings`() {
        assertEquals(Phase.ANSWERED, phase(carrierRing.copy(voiceCommPlayback = true)))
        assertEquals(Phase.ANSWERED, phase(noPerm.copy(voiceCommPlayback = true)))
    }

    private fun Reading(phase: Phase, basis: Basis) = CallPhase.Reading(phase, basis)
}
