/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import com.baba.callvault.server.callwatch.CarrierEndRule.Cause
import com.baba.callvault.server.callwatch.CarrierEndRule.Poll
import com.baba.callvault.server.callwatch.CarrierEndRule.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design §5.14 rows H2, N-H2 and M2 for the end rule. */
class CarrierEndRuleTest {
    private fun run(rule: CarrierEndRule, from: Long, to: Long, poll: (Long) -> Poll): Pair<Long, Verdict.Stop>? {
        var t = from
        while (t <= to) {
            val v = rule.onPoll(poll(t))
            if (v is Verdict.Stop) return t to v
            t += 1_000
        }
        return null
    }

    @Test fun `H2 - an up read restarts the 35 s, then it stops 35 s after the last up`() {
        val r = CarrierEndRule(0, 0, Cause.IDLE)
        val (at, v) = run(r, 0, 200_000) { t -> Poll(t, false, t < 10_000, false) }!!
        assertEquals(45_000L, at); assertEquals("idle", v.cause)
    }

    @Test fun `N-H2 - one signal null forever is dropped, the readable ones decide`() {
        val r = CarrierEndRule(0, 0, Cause.IDLE)
        val (at, _) = run(r, 0, 200_000) { t -> Poll(t, false, false, null) }!!
        assertEquals(35_000L, at)
        assertTrue(r.nullsField().contains("telecom_nulls=36"))
    }

    @Test fun `N-H2 - all signals unreadable stops at 120 s (cap_unreadable), backstop the same`() {
        assertEquals(120_000L to "cap_unreadable", run(CarrierEndRule(0, 0, Cause.IDLE), 0, 300_000) { Poll(it, null, null, null) }!!.let { it.first to it.second.cause })
        assertEquals("backstop_unreadable", run(CarrierEndRule(0, 0, Cause.BACKSTOP), 0, 300_000) { Poll(it, null, null, null) }!!.second.cause)
    }

    @Test fun `N-H2 - a readable up for 5 h stops at the 4 h cap`() {
        val start = 0L
        val r = CarrierEndRule(CarrierEndRule.MAX_LEN_MS - 10_000, start, Cause.BACKSTOP)
        val (at, v) = run(r, CarrierEndRule.MAX_LEN_MS - 10_000, CarrierEndRule.MAX_LEN_MS + 10_000) { Poll(it, null, true, null) }!!
        assertEquals(CarrierEndRule.MAX_LEN_MS, at); assertEquals("max_len", v.cause)
    }

    @Test fun `M2 - a VoIP mode (3) after the carrier IDLE never keeps the carrier session open`() {
        val r = CarrierEndRule(0, 0, Cause.IDLE)
        val (at, _) = run(r, 0, 200_000) { t -> Poll(t, false, CarrierEndRule.modeUp(3), false) }!!
        assertEquals(35_000L, at)
        assertEquals(true, CarrierEndRule.modeUp(2)); assertEquals(true, CarrierEndRule.modeUp(1)); assertEquals(null, CarrierEndRule.modeUp(null))
    }
}
