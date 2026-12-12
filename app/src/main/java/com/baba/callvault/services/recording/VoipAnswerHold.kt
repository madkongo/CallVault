/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.RecorderServiceImpl
import com.baba.callvault.services.call.AnswerWait

/**
 * "Start when they answer" for an app call.
 *
 * The phone-call version delays the start; this one cannot, because the VoIP capture has to open at
 * the audio-mode flip or not at all (see [VoipRecordingCoordinator]). So the capture is started and
 * held **paused** — frames dropped, the microphone untouched — while the host is polled for the call
 * timer on the app's notification (`voipCallAnswered`), and released at the pickup. Measured on
 * WhatsApp; an app that shows no timer never says, and is released at once.
 */
object VoipAnswerHold {

    /** How often the host is asked; the same cadence as [AnswerWait]. */
    const val POLL_MS = AnswerWait.POLL_MS

    /** The same ceiling as the phone-call wait, for the same reason: a hold must never eat a call. */
    const val MAX_HOLD_MS = AnswerWait.MAX_WAIT_MS

    /**
     * How long a notification that is not there yet is waited for. Call notifications follow the
     * audio by a moment — the late-caller retries exist for the same reason — and a hold that gave
     * up on the first poll would miss most calls it was meant to help.
     */
    const val NOTIFICATION_GRACE_MS = 5_000L

    enum class Decision { HOLD, RELEASE }

    /**
     * Whether "Start when they answer" holds this call's encode: the setting is on, the calling app is known (its
     * notification is what is read), and either the call was recognised by its audio mode or its package has a PROVEN
     * answer signal ([answerSignalProven], [com.baba.callvault.data.voip.VoipAnswerSignal]).
     *
     * A normal-mode call (LINE in MODE_NORMAL, BabApps item 108; review C31 rework) is held only with that proof (G03-C, design
     * §4.4, #178). Without it LINE's call notice is an unknown shape: an ongoing notice with `showChronometer=false`, which
     * NotificationCompat writes on every notification, reads RINGING, so a hold would drop the call's audio until an answer
     * that never shows. A hold on an unproven signal can lose an answered call; recording the ring loses nothing. So an
     * unproven normal-mode call is recorded from the ring, and [learnsAnswerSignal] watches it for the proof.
     */
    fun applies(recordFromAnswer: Boolean, callPackage: String?, viaNormalMode: Boolean, answerSignalProven: Boolean = false): Boolean =
        recordFromAnswer && callPackage != null && (!viaNormalMode || answerSignalProven)

    enum class Plan { HOLD, LEARN, NONE }

    /**
     * What the coordinator does with the answer for a call that just started (G03-C, #178): the one place that reads the package's
     * proof ([com.baba.callvault.data.voip.VoipAnswerSignal.proven]) and turns it into [applies] / [learnsAnswerSignal], so the
     * hold choice is a behaviour a test can drive and not a call site to read.
     */
    fun plan(context: android.content.Context, recordFromAnswer: Boolean, callPackage: String?, viaNormalMode: Boolean): Plan {
        val proven = callPackage != null && com.baba.callvault.data.voip.VoipAnswerSignal.proven(context, callPackage)
        return when {
            applies(recordFromAnswer, callPackage, viaNormalMode, proven) -> Plan.HOLD
            learnsAnswerSignal(recordFromAnswer, callPackage, viaNormalMode, proven) -> Plan.LEARN
            else -> Plan.NONE
        }
    }

    /**
     * Whether an unheld normal-mode call is polled for learning only: the setting is on, the app is known, the call came from the
     * audio pair, and its package has no proof yet. The poll never holds, releases or announces anything.
     */
    fun learnsAnswerSignal(recordFromAnswer: Boolean, callPackage: String?, viaNormalMode: Boolean, answerSignalProven: Boolean): Boolean =
        recordFromAnswer && callPackage != null && viaNormalMode && !answerSignalProven

    /**
     * Whether a learning poll proves the answer signal: the host read RINGING earlier in this call and now reads ANSWERED. An
     * answer with no ring before it proves nothing (the call may simply have been answered before the first poll, or be an
     * outgoing one), and nor does RINGING alone.
     */
    fun provesAnswerSignal(answered: Int?, seenRinging: Boolean): Boolean = seenRinging && answered == RecorderServiceImpl.VOIP_ANSWERED

    /**
     * Whether a call that ends while its encode is still held is thrown away as unanswered. Only a mode-path call:
     * that is the measured WhatsApp case (Q36). A normal-mode call is kept whatever held it, because nothing about
     * its answer is proven.
     */
    fun discardAsUnanswered(heldForAnswer: Boolean, viaNormalMode: Boolean): Boolean = heldForAnswer && !viaNormalMode

    /**
     * Whether a normal-mode call (LINE) that was never held is discarded at its end as unanswered (audit #8). The hold
     * cannot run for it (its notice is no proven answer signal, see [applies]), so the end decides, and only on all of:
     * "start when they answer" is on, no answer sign was seen, the far side had no real audio over the whole call, the
     * recorder did not die, the capture was built the normal way (a capture that needed recovery cannot be trusted to
     * have heard the far side), and the call is no longer than a hold may last ([MAX_HOLD_MS]). Any one missing keeps it.
     */
    /**
     * Near-side speech that makes a call an answered one: a user waiting through an unanswered ring does not talk, a
     * user in an answered call does. At or above this the call is kept whatever the far side's capture said.
     */
    const val NEAR_SPEECH_KEEP_MS = 1_500L

    private val NEAR_SPEECH = Regex("nearSpeechMs=(\\d+)")

    /** The recorder's near-speech figure from the capture health, or null (an older recorder: unmeasured). */
    fun nearSpeechMsIn(health: String?): Long? = health?.let { NEAR_SPEECH.find(it)?.groupValues?.get(1)?.toLongOrNull() }

    // Only when this package's far side was heard on an earlier normal-mode call ([farProven], FarCaptureProof): without
    // it, a silent far side can be a far capture that failed or that the app opted out of, and the call is kept.
    fun neverAnsweredNormalMode(
        settingOn: Boolean, viaNormalMode: Boolean, answerSeen: Boolean, farHeard: Boolean,
        daemonDied: Boolean, captureNormal: Boolean, recordedMs: Long?, nearSpeechMs: Long?, farProven: Boolean,
    ): Boolean = settingOn && viaNormalMode && !answerSeen && !farHeard && !daemonDied && captureNormal &&
        recordedMs != null && recordedMs <= MAX_HOLD_MS &&
        nearSpeechMs != null && nearSpeechMs < NEAR_SPEECH_KEEP_MS && farProven

    /**
     * Why a started app call is discarded at its end, or null to keep it. Unanswered is asked FIRST (review N17): a
     * held call's clock stops at the hold, so a 22 s unanswered ring has well under 3 s of audio and no far side,
     * which also reads as [VoipStubPolicy.endedBeforeCapture]. Said that way, the log blamed the capture for
     * a call nobody picked up.
     */
    fun endDiscardReason(unanswered: Boolean, wroteAnything: Boolean, recordedMs: Long?, farHeard: Boolean): VoipOutcome.Reason? = when {
        unanswered -> VoipOutcome.Reason.UNANSWERED
        wroteAnything && VoipStubPolicy.endedBeforeCapture(recordedMs, farHeard) -> VoipOutcome.Reason.ENDED_BEFORE_CAPTURE
        else -> null
    }

    /**
     * What to do on a poll that got [answered] from the host (null = the host has no such method),
     * [elapsedMs] into the hold, given whether an earlier poll already [seenRinging] and whether the ring
     * listener saw the call answered ([ringAnswered]).
     *
     * Once the ringing has been seen, only an answer releases: at hang-up WhatsApp removes its
     * notification before the audio mode drops (measured 2026-09-22), and releasing on that
     * published the last 1.5 s of an unanswered call as a recording. The call's end discards a
     * hold that is still on, so waiting costs nothing.
     */
    fun decide(answered: Int?, elapsedMs: Long, seenRinging: Boolean, ringAnswered: Boolean = false): Decision = when {
        elapsedMs >= MAX_HOLD_MS -> Decision.RELEASE
        answered == RecorderServiceImpl.VOIP_ANSWERED -> Decision.RELEASE
        // The ring listener saw this app's ringing call picked up (VoipRingMemory ANSWERED_RING): an answer read
        // independently of the notification the host reads, which can be the wrong one of the app (review C49).
        ringAnswered -> Decision.RELEASE
        // The host could not read the notice at all: unknown is never "still ringing", so a blind hold is released (nothing is lost by recording from now).
        answered == RecorderServiceImpl.VOIP_UNKNOWN -> Decision.RELEASE
        seenRinging -> Decision.HOLD
        answered == RecorderServiceImpl.VOIP_RINGING -> Decision.HOLD
        answered == RecorderServiceImpl.VOIP_NO_NOTIFICATION && elapsedMs < NOTIFICATION_GRACE_MS -> Decision.HOLD
        else -> Decision.RELEASE
    }
}
