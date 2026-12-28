/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.telephony.TelephonyManager

/**
 * What a phone-state broadcast may do to the recording session.
 *
 * The device-wide [TelephonyManager.ACTION_PHONE_STATE_CHANGED] is the call. The per-SIM broadcast
 * also fires for the SIM that is not in the call, and that one says IDLE. Treating it as the call
 * ends the session while the call is still up, or leaves the standby notice up after the real end
 * because that end then finds no session to stop.
 */
internal object SimPhoneState {

    enum class Role {
        /** Run the session: start, offer Record, or stop when the call ends. */
        SESSION,

        /** Name the SIM. Do not start or end the session. */
        HINT,

        /** Do nothing to the session. */
        IGNORE,
    }

    fun role(action: String?, state: String?): Role = when (action) {
        TelephonyManager.ACTION_PHONE_STATE_CHANGED -> Role.SESSION
        ActiveCallSim.ACTION_SUBSCRIPTION_PHONE_STATE ->
            if (state != null && state != TelephonyManager.EXTRA_STATE_IDLE) Role.HINT else Role.IGNORE
        else -> Role.IGNORE
    }
}
