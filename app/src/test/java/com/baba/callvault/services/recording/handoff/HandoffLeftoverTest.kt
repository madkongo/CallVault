/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import com.baba.callvault.services.recording.handoff.HandoffLeftover.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class HandoffLeftoverTest {
    private fun d(held: Boolean = true, live: Boolean = false, stopping: Boolean = false, pending: Boolean = false, call: Boolean = false) =
        HandoffLeftover.decide(held, live, stopping, pending, call)

    @Test fun nothing_held_means_nothing_to_do() = assertEquals(Decision.NOTHING_HELD, d(held = false))

    @Test fun a_finished_session_leftover_with_no_call_is_released() = assertEquals(Decision.RELEASE, d())

    @Test fun a_session_that_was_told_to_stop_but_still_holds_is_released() = assertEquals(Decision.RELEASE, d(live = true, stopping = true))

    @Test fun a_live_session_during_a_call_is_never_touched() = assertEquals(Decision.CALL_ACTIVE, d(live = true, call = true))

    @Test fun a_live_session_with_no_call_signal_is_a_drain_nobody_owns_and_is_stopped() = assertEquals(Decision.STOP_STALE_LIVE, d(live = true))

    @Test fun a_session_waiting_for_its_delivery_is_live() = assertEquals(Decision.LIVE_SESSION, d(pending = true))

    @Test fun any_call_signal_wins() {
        assertEquals(Decision.CALL_ACTIVE, d(call = true))
        assertEquals(Decision.CALL_ACTIVE, d(live = true, stopping = true, call = true))
    }
}
