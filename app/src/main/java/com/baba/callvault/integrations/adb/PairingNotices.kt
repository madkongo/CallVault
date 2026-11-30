/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.R
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/** Which text the pairing service shows for each way a pairing ends (N2-070), kept apart from the service so it runs without one. */
object PairingNotices {

    /** The notice text for an ending that did not pair. Every outcome has its own. */
    fun failTextRes(outcome: PairingOutcome): Int = when (outcome) {
        PairingOutcome.NO_WIFI -> R.string.notif_pairing_fail_no_wifi
        PairingOutcome.WD_NEVER_ON -> R.string.notif_pairing_fail_wd_never_on
        PairingOutcome.NO_DIALOG -> R.string.notif_pairing_fail_no_dialog
        PairingOutcome.WRONG_CODE -> R.string.notif_pairing_fail_wrong_code
        PairingOutcome.DID_NOT_FINISH -> R.string.notif_pairing_fail_other
        PairingOutcome.STUCK -> R.string.notif_pairing_fail_stuck
    }

    /** The discovery cap ends the pairing with NO_DIALOG, unless the user already submitted a code or the pairing service was found. */
    fun discoveryCapOutcome(pairingHandled: Boolean, portFound: Boolean): PairingOutcome? =
        if (pairingHandled || portFound) null else PairingOutcome.NO_DIALOG

    /** What the user is told after `pair()` returned true. */
    enum class PairedNotice { SUCCESS, UNPROVEN }

    fun pairedNotice(proven: Boolean): PairedNotice = if (proven) PairedNotice.SUCCESS else PairedNotice.UNPROVEN
}

/** Why the connect after a successful pairing did not come up, as the text that finishes "can't reach Wireless debugging yet: ..." (N2-070). */
enum class UnprovenCause(val textRes: Int, private val template: AdbLines) {
    NO_WIFI(R.string.notif_pairing_cause_no_wifi, AdbLines.UC_NO_WIFI),
    WD_OFF(R.string.notif_pairing_cause_wd_off, AdbLines.UC_WD_OFF),
    NO_ANSWER(R.string.notif_pairing_cause_other, AdbLines.UC_NO_ANSWER);

    fun line(): SafeLine = SafeLine.of(template)

    companion object {
        /** Wi-Fi first, then the switch; [wdEnabled] is read only when Wi-Fi is not already the cause. An unreadable Wi-Fi is not blamed. */
        fun of(wifi: WifiState, wdEnabled: () -> Boolean): UnprovenCause = when {
            wifi == WifiState.NOT_CONNECTED -> NO_WIFI
            !wdEnabled() -> WD_OFF
            else -> NO_ANSWER
        }
    }
}
