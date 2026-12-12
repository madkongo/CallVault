/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines

/**
 * BabApps #469: a START that looks like an app call ([RecordingPolicy.AppCallAtStart.HAND_OFF]) is handed to the app-call recorder,
 * and the phone-call service stands down only once that recorder has PROVABLY taken it (DESIGN-CHECKLIST Q34).
 *
 * The hand-off is a PLAIN start of the keep-alive (never `ACTION_VOIP_RECORD_NOW`, which records whatever the user's per-app list says
 * and reaches a detector that has not synced yet, sweep H2). The keep-alive's own `sync()` starts the detector, which sees the
 * ongoing call and applies the user's rules. This waits a bounded, stop-aware time for [VoipArmState] to show it.
 *
 * Not proven means NO phone-call capture of this call: recording is both sides or nothing, never mic-only (owner rule). The caller
 * writes the reason and, when the user's rules say this call should have been recorded, tells them.
 *
 * Runs on the service's IO thread, never on main. Times come from [clock] and waits go through [sleep], so tests use a fake clock.
 */
class AppCallHandOff(
    private val startKeepAlive: () -> KeepAliveStart,
    private val voipRecording: () -> Boolean,
    private val arm: () -> VoipArmState.Snapshot,
    private val stopped: () -> Boolean,
    private val clock: () -> Long,
    private val sleep: (Long) -> Unit,
) {

    /** What starting the keep-alive gave. */
    enum class KeepAliveStart { ACCEPTED, REFUSED, SWITCH_RUNNING }

    /** What proved the app-call path has the call (#484 R2: a closed set, so the line never takes a free text). [text] is the line's word. */
    enum class Proof(val text: String) {
        RECORDING("recording"),
        ARMED("armed"),
        EXCLUDED_BY_RULE("excluded by the user's rule"),
    }

    /** Why nothing took the call in time (#484 R2: a closed set). [text] is the line's cause. */
    enum class NotProvenWhy(val text: String) {
        KEEP_ALIVE_REFUSED("the keep-alive start was refused"),
        SWITCH_RUNNING("a mode switch is running, the keep-alive was not started"),
        DETECTOR_NOT_STARTED("the app-call detector did not start"),
        DETECTOR_NOT_TAKING("the app-call detector is running but did not take the call"),
    }

    sealed class Outcome {
        /** The app-call path has the call. [proof] names the proof, for the always-on line. */
        data class Proven(val afterMs: Long, val proof: Proof) : Outcome() {
            val how: String get() = proof.text
        }

        /** Nothing took it within [PROOF_WAIT_MS]. [why] is the always-on cause. */
        data class NotProven(val why: NotProvenWhy) : Outcome() {
            val reason: String get() = why.text
        }

        /** A STOP for this call arrived while waiting: the call is over. */
        data class Stopped(val afterMs: Long) : Outcome()
    }

    fun run(): Outcome {
        val start = clock()
        val deadline = start + PROOF_WAIT_MS
        val keepAlive = runCatching { startKeepAlive() }.getOrElse { KeepAliveStart.REFUSED }
        while (true) {
            proof()?.let { return Outcome.Proven(clock() - start, it) }
            val now = clock()
            if (stopped()) return Outcome.Stopped(now - start)
            if (now >= deadline) return Outcome.NotProven(reason(keepAlive))
            sleep(SLICE_MS)
        }
    }

    private fun proof(): Proof? {
        if (voipRecording()) return Proof.RECORDING
        return when (arm().phase) {
            VoipArmState.Phase.ARMED -> Proof.ARMED
            VoipArmState.Phase.EXCLUDED_BY_RULE -> Proof.EXCLUDED_BY_RULE
            VoipArmState.Phase.IDLE -> null
        }
    }

    private fun reason(keepAlive: KeepAliveStart): NotProvenWhy = when {
        keepAlive == KeepAliveStart.REFUSED -> NotProvenWhy.KEEP_ALIVE_REFUSED
        keepAlive == KeepAliveStart.SWITCH_RUNNING -> NotProvenWhy.SWITCH_RUNNING
        !arm().registered -> NotProvenWhy.DETECTOR_NOT_STARTED
        else -> NotProvenWhy.DETECTOR_NOT_TAKING
    }

    companion object {
        /** The always-on line of how a hand-off ended (#469), from the typed outcome: the proof or the cause comes from a closed set. */
        fun line(outcome: Outcome): SafeLine = when (outcome) {
            is Outcome.Proven -> SafeLine.of(VoipLines.HANDOFF_PROVEN, Arg.line(SafeLine.of(proofTemplate(outcome.proof))), Arg.ms(outcome.afterMs))
            is Outcome.Stopped -> SafeLine.of(VoipLines.HANDOFF_STOPPED, Arg.ms(outcome.afterMs))
            is Outcome.NotProven -> SafeLine.of(VoipLines.HANDOFF_NOT_PROVEN, Arg.line(SafeLine.of(whyTemplate(outcome.why))))
        }

        /** The proof's words, one template each, the bytes of [Proof.text]. */
        fun proofTemplate(proof: Proof): VoipLines = when (proof) {
            Proof.RECORDING -> VoipLines.HANDOFF_PROOF_RECORDING
            Proof.ARMED -> VoipLines.HANDOFF_PROOF_ARMED
            Proof.EXCLUDED_BY_RULE -> VoipLines.HANDOFF_PROOF_EXCLUDED_BY_RULE
        }

        /** The cause's words, one template each, the bytes of [NotProvenWhy.text]. */
        fun whyTemplate(why: NotProvenWhy): VoipLines = when (why) {
            NotProvenWhy.KEEP_ALIVE_REFUSED -> VoipLines.HANDOFF_WHY_KEEP_ALIVE_REFUSED
            NotProvenWhy.SWITCH_RUNNING -> VoipLines.HANDOFF_WHY_SWITCH_RUNNING
            NotProvenWhy.DETECTOR_NOT_STARTED -> VoipLines.HANDOFF_WHY_DETECTOR_NOT_STARTED
            NotProvenWhy.DETECTOR_NOT_TAKING -> VoipLines.HANDOFF_WHY_DETECTOR_NOT_TAKING
        }

        /** How long the phone-call service waits for the app-call path to take the call (brief C2: up to 3 s). */
        const val PROOF_WAIT_MS = 3_000L

        /** One wait turn; the stop and the proof are read between turns. */
        const val SLICE_MS = 100L

        /** Whether the user's settings say this app call should have been recorded (or offered), so a miss is told. */
        fun shouldHaveBeenRecorded(recordingAllowed: Boolean, voipEnabled: Boolean, autoStart: Boolean): Boolean =
            recordingAllowed && RecordingPolicy.forVoipCall(voipEnabled, autoStart) != RecordingPolicy.VoipAction.IGNORE
    }
}
