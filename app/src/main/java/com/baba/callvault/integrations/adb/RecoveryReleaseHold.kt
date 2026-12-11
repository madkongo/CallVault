/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * Whether the release at the end of an ADB use leaves Wireless debugging on, because the recorder is still down (BabApps G04-C,
 * #143, N2-123).
 *
 * A failed launch attempt used to switch the switch off again at once, so every retry of a recorder that could not be reached paid
 * a fresh write, a fresh adbd restart and a fresh port search. While the recorder is down and WE switched the switch on, leaving it
 * on IS the "needed" in WHEN_NEEDED: the next attempt finds the same port. Only our own switch is ever held (R-undo): a switch the
 * user or another tool turned on is never ours to hold or to undo, and the ordinary release rules still decide it.
 *
 * Every input must be a positive reading: an unknown recorder state, an unreadable ledger or an unknown Wi-Fi never holds, so the
 * ordinary release (which was always the behaviour) runs.
 */
object RecoveryReleaseHold {

    /** The situation at the end of an ADB use. */
    data class Situation(
        /** The built-in (embedded ADB) transport is the one in use; Shizuku mode never holds. */
        val builtInMode: Boolean,
        val recorderUp: Boolean,
        /** Carrier or VoIP recording is switched on: there is a recorder to wait for. */
        val recordingOn: Boolean,
        /** The ledger says the switch is ON and ours, and the user has not said they want it on. */
        val ownOnSwitch: Boolean,
        val wifi: WifiState,
    )

    fun holds(s: Situation): Boolean =
        s.builtInMode && !s.recorderUp && s.recordingOn && s.ownOnSwitch && s.wifi == WifiState.CONNECTED
}
