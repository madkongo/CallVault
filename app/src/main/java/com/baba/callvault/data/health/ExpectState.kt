/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.services.recording.RecordingPolicy

/**
 * The four settings that decide whether the user expects a phone call recorded (G12-A2, design W3-G12 §3.2): the master switch,
 * phone-call recording, and the auto-record switch of each direction. The same rule the sweep used with the live settings, now
 * kept in a history so a call is judged by the settings of ITS time (N2-088).
 */
data class ExpectState(val master: Boolean, val carrier: Boolean, val autoIn: Boolean, val autoOut: Boolean) {

    /** Whether a call of this direction was expected to be recorded under these settings. */
    fun expects(incoming: Boolean): Boolean =
        master && RecordingPolicy.expectsCarrierRecording(carrierEnabled = carrier, autoRecordForDirection = if (incoming) autoIn else autoOut)

    companion object {
        /** The settings as they are now. */
        fun fromPreferences(p: AppPreferences) = ExpectState(
            master = p.getRecordingState().isRecordingAllowed, carrier = p.isCarrierRecordingEnabled(),
            autoIn = p.isAutoRecordIncomingEnabled(), autoOut = p.isAutoRecordOutgoingEnabled(),
        )
    }
}

/** What a reading was taken for. Only [SHUTDOWN] has a meaning of its own (a clean end of a boot). */
enum class ReadingKind(val code: Char) { START('s'), SWEEP('w'), SETTINGS('c'), CALL_END('e'), SHUTDOWN('d') }

/** One paired clock reading (§3.2): the wall clock and the elapsed clock at the same moment, and the boot they belong to. */
data class ClockReading(val wallMs: Long, val elapsedMs: Long, val bootCount: Int, val kind: ReadingKind)

/**
 * One boundary of the settings history: the state in force from [wallMs] on. A [late] boundary was repaired at an app start (its
 * write was lost to a kill), so it happened somewhere in [fromWallMs]..[wallMs]. [state] null is an entry that could not be read
 * (a downgrade, a newer format, damage): a quarantined boundary of unknown content.
 */
data class ExpectBoundary(val state: ExpectState?, val wallMs: Long, val fromWallMs: Long, val late: Boolean, val bootCount: Int = -1) {
    companion object {
        fun at(state: ExpectState, wallMs: Long, bootCount: Int = -1) = ExpectBoundary(state, wallMs, wallMs, late = false, bootCount = bootCount)
    }
}
