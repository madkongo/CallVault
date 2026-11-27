/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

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

    sealed class Outcome {
        /** The app-call path has the call. [how] names the proof, for the always-on line. */
        data class Proven(val afterMs: Long, val how: String) : Outcome()

        /** Nothing took it within [PROOF_WAIT_MS]. [reason] is the always-on cause. */
        data class NotProven(val reason: String) : Outcome()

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

    private fun proof(): String? {
        if (voipRecording()) return "recording"
        return when (arm().phase) {
            VoipArmState.Phase.ARMED -> "armed"
            VoipArmState.Phase.EXCLUDED_BY_RULE -> "excluded by the user's rule"
            VoipArmState.Phase.IDLE -> null
        }
    }

    private fun reason(keepAlive: KeepAliveStart): String = when {
        keepAlive == KeepAliveStart.REFUSED -> "the keep-alive start was refused"
        keepAlive == KeepAliveStart.SWITCH_RUNNING -> "a mode switch is running, the keep-alive was not started"
        !arm().registered -> "the app-call detector did not start"
        else -> "the app-call detector is running but did not take the call"
    }

    companion object {
        /** How long the phone-call service waits for the app-call path to take the call (brief C2: up to 3 s). */
        const val PROOF_WAIT_MS = 3_000L

        /** One wait turn; the stop and the proof are read between turns. */
        const val SLICE_MS = 100L

        /** Whether the user's settings say this app call should have been recorded (or offered), so a miss is told. */
        fun shouldHaveBeenRecorded(recordingAllowed: Boolean, voipEnabled: Boolean, autoStart: Boolean): Boolean =
            recordingAllowed && RecordingPolicy.forVoipCall(voipEnabled, autoStart) != RecordingPolicy.VoipAction.IGNORE
    }
}
