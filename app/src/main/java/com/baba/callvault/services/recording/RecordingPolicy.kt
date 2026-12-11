/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.call.AutoRecord

/**
 * What CallVault does when a call starts — the whole decision, in one place and free of Android.
 *
 * Both kinds of call have the same three states, and until now each was missing a different one:
 *
 * |               | Off                   | Ask me                   | Automatic            |
 * |---------------|-----------------------|--------------------------|----------------------|
 * | Phone calls   | *was missing*         | auto-record off          | auto-record on       |
 * | App calls     | VoIP recording off    | *was missing*            | VoIP recording on    |
 *
 * The phone-call gap was the surprising one. Turning both auto-record switches off looks like "don't
 * record my phone calls", but it is the **Ask me** state: CallVault still posts a standby
 * notification with a Record button on every single call. Someone recording only app calls got
 * prompted about every phone call they took, which is what made a real Off state necessary rather
 * than a documentation fix.
 *
 * Kept pure so the matrix can be tested exhaustively without a device: this is the code that decides
 * whether a call is recorded at all, and a mistake in it is silent — you find out afterwards, from
 * the recording that does not exist.
 */
internal object RecordingPolicy {

    /** What should happen to a carrier call. */
    enum class CarrierAction {
        /** Do nothing at all: no capture, no notification. "App calls only". */
        IGNORE,

        /** Offer to record it — the standby notification with its Record action. */
        OFFER,

        /**
         * #375: auto-record is on, but one of the user's rules (an ignored contact, a withheld number with
         * ignore-anonymous, cross-country, record-only-selected) skipped this call. The same standby with Record, on the
         * quiet channel: no heads-up for a caller the user chose not to record.
         */
        OFFER_QUIET,

        /** Start recording without asking. */
        RECORD,
    }

    /** What should happen to an app (VoIP) call. */
    enum class VoipAction {
        /** Not watching for app calls at all. */
        IGNORE,

        /** Detected, but the user decides — show the prompt. */
        OFFER,

        /** Start recording without asking. */
        RECORD,
    }

    /**
     * @param carrierEnabled The master switch. False means phone calls are not CallVault's business.
     * @param autoRecord     Whether the per-direction rules (direction switch, plus the anonymous /
     *                       cross-country / ignored-contact filters) chose to record **this** call, and which rule
     *                       skipped it when the direction's auto-record is on.
     */
    fun forCarrierCall(carrierEnabled: Boolean, autoRecord: AutoRecord): CarrierAction = when {
        !carrierEnabled -> CarrierAction.IGNORE
        autoRecord.record -> CarrierAction.RECORD
        autoRecord.ruleSkip != null -> CarrierAction.OFFER_QUIET
        else -> CarrierAction.OFFER
    }

    /**
     * @param voipEnabled Whether app-call recording is switched on at all.
     * @param autoStart   Within that, whether a detected call starts recording by itself.
     */
    fun forVoipCall(voipEnabled: Boolean, autoStart: Boolean): VoipAction = when {
        !voipEnabled -> VoipAction.IGNORE
        autoStart -> VoipAction.RECORD
        else -> VoipAction.OFFER
    }

    /**
     * Whether a carrier call the user did *not* get should count against the setup's health.
     *
     * The status card sweeps the call log for calls that should have been recorded and were not. In
     * "app calls only" mode every phone call is such a call by construction, so without this the card
     * would fill with gaps for calls deliberately ignored — turning a feature into an alarm.
     */
    fun expectsCarrierRecording(carrierEnabled: Boolean, autoRecordForDirection: Boolean): Boolean =
        carrierEnabled && autoRecordForDirection

    /**
     * Whether the audio and Telecom say an app call is up: the WIDE read (it was `standsDownForAppCall` before BabApps #469).
     *
     * It is no longer the stand-down rule at a start (that is [appCallAtStart], which also needs a proven receiver). It stays the
     * gate that keeps a LATE carrier capture off an app call (G06-B §2.8): there, "looks like an app call" is enough to wait.
     *
     * The carrier pipeline is started by the phone-state broadcast, which fires for app calls too —
     * so on One UI a WhatsApp call had it create a second recording, named from the call log (an
     * unrelated contact) and empty, because the daemon was already busy with the real one. Standing
     * down fixed that.
     *
     * The danger is standing down for a call that is genuinely the carrier's, because then nobody
     * records it and the user finds out afterwards, from the recording that does not exist. That is
     * why [carrierCallUp] is consulted and why it wins over the audio mode: an IMS or Wi-Fi call can
     * itself sit in `MODE_IN_COMMUNICATION`, which the mode check alone reads as an app call.
     *
     * @param voipEnabled           app-call recording switched on at all. Off means this whole rule
     *                              is inert — the behaviour before app calls existed.
     * @param voipRecording         the app-call path already has this call.
     * @param carrierCallUp         Telecom reports a call from a *managed* ConnectionService, which
     *                              an app call never is. See [VoipTelephonyGate].
     * @param modeIsInCommunication the audio mode says an app call, covering the ~230 ms in which
     *                              telephony fires before the app call has been detected.
     */
    fun appCallLooksActive(
        voipEnabled: Boolean,
        voipRecording: Boolean,
        carrierCallUp: Boolean,
        modeIsInCommunication: Boolean
    ): Boolean = when {
        !voipEnabled -> false
        // A real carrier call is recorded even while an app call is being recorded (review C1). The app-call
        // recording is ended by its own path when the phone call is answered (VoipCallDetector.abortForCarrierCall,
        // which runs on the main thread before this service's start is handled); standing down here as well
        // left the phone call recorded by nobody.
        carrierCallUp -> false
        voipRecording -> true
        else -> modeIsInCommunication
    }

    /** What the phone-call service does at a START when app-call recording may own the call (BabApps #469). */
    enum class AppCallAtStart {
        /** Not an app call by the wide read: record it as a phone call, as before. */
        CARRIER,

        /** An app call, and the app-call path has PROVABLY taken it (recording, armed, or excluded by the user's rule). */
        STAND_DOWN,

        /** It looks like an app call, but no app-call recorder has it: hand it over and wait for the proof. Never a carrier capture. */
        HAND_OFF,
    }

    /**
     * The NARROW start-time rule (BabApps #469, DESIGN-CHECKLIST Q34): the phone-call service stands down only when the receiver is
     * proven. The audio mode alone proved nothing; with no detector running, a WhatsApp call was recorded by nobody.
     *
     * @param armPhase what the in-process detector holds for the call up now ([VoipArmState]).
     */
    fun standsDownAtStart(
        voipEnabled: Boolean,
        voipRecording: Boolean,
        carrierCallUp: Boolean,
        armPhase: VoipArmState.Phase,
    ): Boolean = when {
        !voipEnabled -> false
        carrierCallUp -> false
        voipRecording -> true
        else -> armPhase != VoipArmState.Phase.IDLE
    }

    /** Both reads together, for the START: [CARRIER] unless the wide read says an app call; then proven or handed off. */
    fun appCallAtStart(
        voipEnabled: Boolean,
        voipRecording: Boolean,
        carrierCallUp: Boolean,
        modeIsInCommunication: Boolean,
        armPhase: VoipArmState.Phase,
    ): AppCallAtStart = when {
        !appCallLooksActive(voipEnabled, voipRecording, carrierCallUp, modeIsInCommunication) -> AppCallAtStart.CARRIER
        standsDownAtStart(voipEnabled, voipRecording, carrierCallUp, armPhase) -> AppCallAtStart.STAND_DOWN
        else -> AppCallAtStart.HAND_OFF
    }

    /**
     * Review N29: with app-call recording OFF, whether this phone-call start is for a call that looks self-managed
     * (Meet, Slack, WhatsApp on One UI): Telecom is readable and reports no managed call, yet the audio mode is
     * the app-call one. Only ever NAMED, in the always-on log; the carrier recording still starts. Standing down
     * would lose a real carrier call on any phone whose Telecom answers wrongly at the instant of the off-hook,
     * which cannot be ruled out without testing on many phones. The recording that results is judged by the
     * silence check (N28), so a silent one is flagged rather than stored as Verified.
     */
    fun startsForSelfManagedCall(
        voipEnabled: Boolean,
        telecomReadable: Boolean,
        managedCallUp: Boolean,
        modeIsInCommunication: Boolean,
    ): Boolean = !voipEnabled && telecomReadable && !managedCallUp && modeIsInCommunication

    /**
     * Audit #9 (N29): the end of a phone-call recording that was started for a call named self-managed
     * ([startsForSelfManagedCall]). The recording always starts (a real carrier call is never lost on a wrong Telecom
     * answer); when the silence check then says nothing was heard, it is thrown away quietly, with no "silent call"
     * notice: it was Meet or Slack, not a call to record. Anything heard keeps it. A lost recorder is its own failure
     * (it has its own message) and is left to that path.
     */
    fun discardsSilentSelfManagedCall(
        selfManagedStart: Boolean,
        silence: com.baba.callvault.server.CaptureSilence.Verdict,
        daemonLost: Boolean,
        carrierRow: SelfManagedCallLogCheck.Row,
    ): Boolean = isSilentSelfManagedCandidate(selfManagedStart, silence, daemonLost) &&
        carrierRow == SelfManagedCallLogCheck.Row.ABSENT

    /** The first half of [discardsSilentSelfManagedCall]: what must hold before the call log is even asked. */
    fun isSilentSelfManagedCandidate(
        selfManagedStart: Boolean,
        silence: com.baba.callvault.server.CaptureSilence.Verdict,
        daemonLost: Boolean,
    ): Boolean = selfManagedStart && !daemonLost && silence == com.baba.callvault.server.CaptureSilence.Verdict.NOTHING_HEARD
}
