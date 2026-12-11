/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.MicOpHealPolicy.FailureKind

/**
 * What the stuck-microphone heal last failed at, kept across restarts, and what part of it the user is shown.
 * Everything is always in the log; the user sees only what they can act on or what keeps failing.
 */
object MicHealProblem {
    /** A restart that did not happen shows on Home only after this many failed attempts in a row. */
    const val REQUIRED_STREAK = 3

    data class State(val kind: FailureKind?, val streak: Int) {
        companion object { val NONE = State(null, 0) }
    }

    enum class Shown { HELD_BY_OTHER, RESTART_FAILED, OWN_CAPTURE }

    /** The state after a heal: [failure] null = the indicator is clear (or was never held). */
    fun next(prev: State, failure: FailureKind?): State = when {
        failure == null -> State.NONE
        // Nothing was learned: the attempt was held off, or the recorder was busy. Keep what is stored.
        failure == FailureKind.RESPAWN_BACKING_OFF || failure == FailureKind.RECORDER_BUSY -> prev
        // A leftover capture no microphone op backs says nothing about the indicator: never replace what the user is shown.
        failure == FailureKind.STRAYS_REMAIN -> prev
        failure == FailureKind.SUCCESSOR_DID_NOT_START && prev.kind == failure -> State(failure, prev.streak + 1)
        else -> State(failure, 1)
    }

    fun shown(state: State): Shown? = when (state.kind) {
        FailureKind.OTHER_SHELL_PROCESS, FailureKind.STILL_HELD_AFTER_REPLACE -> Shown.HELD_BY_OTHER
        FailureKind.OWN_CAPTURE_RUNNING -> Shown.OWN_CAPTURE
        FailureKind.SUCCESSOR_DID_NOT_START -> if (state.streak >= REQUIRED_STREAK) Shown.RESTART_FAILED else null
        else -> null
    }

    /** Only a holder the user can stop earns a notification. */
    fun notifies(state: State): Boolean = state.kind == FailureKind.OTHER_SHELL_PROCESS

    fun encode(state: State): String = state.kind?.let { "${it.name}:${state.streak}" } ?: ""

    fun decode(text: String?): State {
        if (text.isNullOrEmpty()) return State.NONE
        val kind = runCatching { FailureKind.valueOf(text.substringBefore(':')) }.getOrNull() ?: return State.NONE
        return State(kind, text.substringAfter(':', "1").toIntOrNull()?.coerceAtLeast(1) ?: 1)
    }
}
