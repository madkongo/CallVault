/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.PreopenCheck.Result
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #569 r4, §1.5 rule W-d' (T36, T37, T38): every pre-open also needs managed != false; null refuses once the witness has answered. */
class PreopenCheckTest {
    private fun fresh(managed: Boolean?, answered: Boolean): ModeAnswer.Fresh {
        val state = GateState(
            CallModeGate.Verdict.OPEN, "open", CallMode.IN_CALL, true, 0, null, answered, 0, null, null,
        )
        return ModeAnswer.Fresh(CallModeGate.Verdict.OPEN, CallMode.IN_CALL, Witness(managed, null, null, "root"), 10L, 12L, state)
    }

    @Test
    fun `managed true passes`() {
        assertEquals(Result.ALLOW, PreopenCheck.decide(fresh(true, answered = true), 0L))
    }

    @Test
    fun `managed false always refuses, it is the evidence that the carrier call is gone`() {
        assertEquals(Result.REFUSE_FALSE, PreopenCheck.decide(fresh(false, answered = true), 0L))
        assertEquals(Result.REFUSE_FALSE, PreopenCheck.decide(fresh(false, answered = false), 0L))
    }

    @Test
    fun `T36 null after the witness answered earlier waits, it is not a spent attempt`() {
        assertEquals(Result.WAIT_NULL, PreopenCheck.decide(fresh(null, answered = true), 0L))
        assertEquals(Result.WAIT_NULL, PreopenCheck.decide(fresh(null, answered = true), PreopenCheck.WITNESS_NULL_WAIT_MS - 1))
    }

    @Test
    fun `T37 null when the witness never answered passes, the mode rule decides`() {
        assertEquals(Result.ALLOW_NEVER_ANSWERED, PreopenCheck.decide(fresh(null, answered = false), 0L))
    }

    @Test
    fun `T38 a null refusal falls back to the mode rule after 120 s`() {
        assertEquals(Result.ALLOW_NULL_TIMEOUT, PreopenCheck.decide(fresh(null, answered = true), PreopenCheck.WITNESS_NULL_WAIT_MS))
        assertEquals("the bound is 120 s", 120_000L, PreopenCheck.WITNESS_NULL_WAIT_MS)
    }

    @Test
    fun `no witness read at all counts as a null`() {
        val f = ModeAnswer.Fresh(CallModeGate.Verdict.OPEN, CallMode.IN_CALL, null, 10L, 12L, fresh(true, true).state)
        assertEquals(Result.WAIT_NULL, PreopenCheck.decide(f, 0L))
    }
}
