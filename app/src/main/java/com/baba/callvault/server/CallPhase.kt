/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Where a call stands, for the sideload hand-over (W5 G04-D2 §2.1): NONE, RINGING or ANSWERED. Pure.
 *
 * The owner rule: the recorder may be swapped while a call is only RINGING, never once the line is OFFHOOK. Anything that cannot be
 * read is ANSWERED (the answer that does nothing), with ONE exception (review r3, M2): a READ_PHONE_STATE that is KNOWN to be missing
 * is not an unknown. Telephony and Telecom reads throw without it, and VoIP recording does not need it, so a VoIP-only user would be
 * "answered" for ever and never get a hand-over. Then the phase comes from the signals that need no permission.
 */
internal object CallPhase {
    enum class Phase { NONE, RINGING, ANSWERED }

    enum class TelephonyRead { IDLE, RINGING, OFFHOOK, UNREAD }

    /** The audio mode, grouped: RINGTONE rings; IN_CALL, IN_COMMUNICATION, screening and the redirects are an answered call. */
    enum class AudioRead { NORMAL, RINGTONE, CALL, UNREAD }

    /**
     * Every signal, tri-state where the read can fail. [appRinging] is the RING ONLY predicate (review r3, M1): a ring still up, never
     * "answered recently". [appAnsweredFresh] is the answer seen within [com.baba.callvault.services.recording.VoipRingMemory.ANSWER_FRESH_MS]
     * and counts as ANSWERED.
     */
    data class Signals(
        val phonePermissionGranted: Boolean,
        val telephony: TelephonyRead,
        val telecomInCall: Boolean?,
        val audio: AudioRead,
        val voipRecording: Boolean,
        val managedCall: Boolean?,
        val appRinging: Boolean,
        val appAnsweredFresh: Boolean,
        /** The in-process detector holds an app call (an answered one, whatever the audio mode says). */
        val appCallHeld: Boolean = false,
        /** A carrier call is LIVE-recording (any live recording state, RECORDING or PAUSED, which follows OFFHOOK; a Standby notice posted at the ring does not count); an answer signal only without the phone permission. */
        val recordingNoticeHeld: Boolean = false,
        /** The call session saw OFFHOOK and no IDLE since: a live carrier call, even when a waiting call rings and the audio mode is not CALL. */
        val carrierOffhookSeen: Boolean = false,
        /** Another app plays USAGE_VOICE_COMMUNICATION audio: an app call that does not use the call system (an answer signal). */
        val voiceCommPlayback: Boolean = false,
    )

    /** Why the phase is what it is, for the log (closed list). */
    enum class Basis { ANSWER_SIGNAL, RING_SIGNAL, TELECOM_ONLY, UNREADABLE, NO_PHONE_PERMISSION_NONE, ALL_CLEAR }

    data class Reading(val phase: Phase, val basis: Basis)

    /** A nullable read for the log (closed list). */
    enum class Tri { YES, NO, UNREAD }

    fun tri(b: Boolean?): Tri = when (b) { true -> Tri.YES; false -> Tri.NO; null -> Tri.UNREAD }

    fun read(s: Signals): Reading {
        // Positive answer signals first: any one of them is an answered call, whatever else is unreadable.
        // r2 M3 / Kotlin M6: the detector's HELD app call (a normal-mode call that shows no call mode, answered long ago) and, with the phone permission
        // known missing, the carrier service's held recording notice (no telephony read exists then) are answered calls too.
        val carrierHeldWithoutPermission = !s.phonePermissionGranted && s.recordingNoticeHeld
        if (s.telephony == TelephonyRead.OFFHOOK || s.audio == AudioRead.CALL || s.voipRecording || s.appAnsweredFresh ||
            s.appCallHeld || carrierHeldWithoutPermission || s.carrierOffhookSeen || s.voiceCommPlayback
        ) {
            return Reading(Phase.ANSWERED, Basis.ANSWER_SIGNAL)
        }
        val ring = s.telephony == TelephonyRead.RINGING || s.appRinging || s.audio == AudioRead.RINGTONE
        // A managed call is a live call, but ONLY when no ring signal is up: Telecom's isInManagedCall is true for a carrier call that is still
        // RINGING, so with the telephony state RINGING (or the ringtone playing) it is a ring, not an answer (G04-D2 fix r1: the emulator smoke read
        // ANSWERED on every plain carrier ring, because this line came before the ring check).
        if (s.managedCall == true && !ring) return Reading(Phase.ANSWERED, Basis.ANSWER_SIGNAL)
        // Unreadable is ANSWERED. A permission KNOWN to be missing excludes telephony and Telecom from the unknowns (r3 M2).
        val phoneReadsUnknown = s.phonePermissionGranted && (s.telephony == TelephonyRead.UNREAD || s.telecomInCall == null)
        if (phoneReadsUnknown || s.audio == AudioRead.UNREAD) return Reading(Phase.ANSWERED, Basis.UNREADABLE)
        if (ring) return Reading(Phase.RINGING, Basis.RING_SIGNAL)
        // Telecom says "in a call" for dialing, ringing and active alike: with no ring signal above it is not a ring.
        if (s.phonePermissionGranted && s.telecomInCall == true) return Reading(Phase.ANSWERED, Basis.TELECOM_ONLY)
        return Reading(Phase.NONE, if (s.phonePermissionGranted) Basis.ALL_CLEAR else Basis.NO_PHONE_PERMISSION_NONE)
    }
}
