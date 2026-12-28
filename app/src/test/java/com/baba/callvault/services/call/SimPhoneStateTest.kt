/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.telephony.TelephonyManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A dual-SIM phone sends SUBSCRIPTION_PHONE_STATE for the SIM that is not in the call, and that
 * broadcast says IDLE. Using it as the call cleared the session, so the real end found nothing to
 * stop and "Call in progress — Not recording" stayed in the shade.
 *
 * Robolectric: the plain Android stubs leave [TelephonyManager] action and state constants null.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SimPhoneStateTest {

    @Test
    fun device_wide_phone_state_runs_the_session_including_idle() {
        listOf(
            TelephonyManager.EXTRA_STATE_RINGING,
            TelephonyManager.EXTRA_STATE_OFFHOOK,
            TelephonyManager.EXTRA_STATE_IDLE,
        ).forEach { state ->
            assertEquals(
                state,
                SimPhoneState.Role.SESSION,
                SimPhoneState.role(TelephonyManager.ACTION_PHONE_STATE_CHANGED, state),
            )
        }
    }

    @Test
    fun a_per_sim_offhook_or_ring_only_names_the_sim() {
        listOf(TelephonyManager.EXTRA_STATE_OFFHOOK, TelephonyManager.EXTRA_STATE_RINGING).forEach { state ->
            assertEquals(
                state,
                SimPhoneState.Role.HINT,
                SimPhoneState.role(ActiveCallSim.ACTION_SUBSCRIPTION_PHONE_STATE, state),
            )
        }
    }

    @Test
    fun a_per_sim_idle_does_not_start_or_end_the_session() {
        assertEquals(
            SimPhoneState.Role.IGNORE,
            SimPhoneState.role(ActiveCallSim.ACTION_SUBSCRIPTION_PHONE_STATE, TelephonyManager.EXTRA_STATE_IDLE),
        )
        assertEquals(
            SimPhoneState.Role.IGNORE,
            SimPhoneState.role(ActiveCallSim.ACTION_SUBSCRIPTION_PHONE_STATE, null),
        )
    }
}
