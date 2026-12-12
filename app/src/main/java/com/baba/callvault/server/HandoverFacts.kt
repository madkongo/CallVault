/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * What the app learns about a sideload hand-over from the recorders and from its own persisted mark (W5 G04-D2 §2.2, §2.7, §2.9, §2.10),
 * as closed values for the typed `HO_*` lines. Pure: nothing here reads a device.
 */
internal object HandoverFacts {

    /** The stale daemon's `handover_child` dump: `none`, `running` or `exit:<n>`. Anything else, and no answer, is [UNREADABLE]: never "fine". */
    enum class ChildState { NONE, RUNNING, EXITED_OK, EXITED_FAILED, UNREADABLE }

    fun childOf(dump: String?): ChildState = when {
        dump == null -> ChildState.UNREADABLE
        dump == "none" -> ChildState.NONE
        dump == "running" -> ChildState.RUNNING
        dump.startsWith("exit:") -> when (dump.removePrefix("exit:").toIntOrNull()) {
            null -> ChildState.UNREADABLE
            0 -> ChildState.EXITED_OK
            else -> ChildState.EXITED_FAILED
        }
        else -> ChildState.UNREADABLE
    }

    /** Where the app's death left the mark: ASKED = the ask was sent but the daemon's answer was not seen, STARTED = the daemon had said it started a successor. */
    enum class LeftAt { BEFORE_ANSWER, AFTER_STARTED }

    fun leftAt(stage: SideloadHandoverRunner.Stage): LeftAt? = when (stage) {
        SideloadHandoverRunner.Stage.NONE -> null
        SideloadHandoverRunner.Stage.ASKED -> LeftAt.BEFORE_ANSWER
        SideloadHandoverRunner.Stage.STARTED -> LeftAt.AFTER_STARTED
    }

    /** The successor's `handover_stayed` dump: true only on a positive `1`. */
    fun stayedOf(dump: String?): Boolean = dump == "1"

    /**
     * Like [lateStartOf], for a ready that runs LATER than the arrival (a replay, BabApps #562): the phase is read now, so the call may have started after the
     * recorder arrived, which is not a late start. Told only when the ring or the answer is known to be at or before the arrival: [ringedAtOrBefore] for
     * a ring, [answeredAgeMs] (measured from the arrival, null when the answer came later or is unknown) for an answer. A carrier call keeps no time, so it is not told.
     */
    fun lateStartOfReplay(phase: CallPhase.Phase, answeredAgeMs: Long?, ringedAtOrBefore: Boolean): SideloadHandoverRunner.Event.LateStart? = when (phase) {
        CallPhase.Phase.NONE -> null
        CallPhase.Phase.RINGING -> if (ringedAtOrBefore) SideloadHandoverRunner.Event.LateStart(0L) else null
        CallPhase.Phase.ANSWERED -> answeredAgeMs?.let { SideloadHandoverRunner.Event.LateStart(it.coerceAtLeast(0L)) }
    }

    /**
     * The line for a recorder that arrived by hand-over, by the call phase at its arm: nothing with no call, `0 ms` during a ring, and for an
     * ANSWERED call the age of the answer when known ([answeredAgeMs], an app call) or unknown (a carrier call: no answer time is kept).
     */
    fun lateStartOf(phase: CallPhase.Phase, answeredAgeMs: Long?): SideloadHandoverRunner.Event.LateStart? = when (phase) {
        CallPhase.Phase.NONE -> null
        CallPhase.Phase.RINGING -> SideloadHandoverRunner.Event.LateStart(0L)
        CallPhase.Phase.ANSWERED -> SideloadHandoverRunner.Event.LateStart(answeredAgeMs?.coerceAtLeast(0L))
    }
}
