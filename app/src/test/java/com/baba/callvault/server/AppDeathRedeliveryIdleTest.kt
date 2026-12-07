/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.AppDeathRedelivery.IdleVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The pure rules of the idle branch (W3-G07 §5.2), next to [AppDeathRedelivery.mayDeliver]. */
class AppDeathRedeliveryIdleTest {

    private fun verdict(
        current: Boolean = true, recording: Boolean = false, running: Boolean? = false, stopped: Boolean? = false, death: Int = 0, day: Int = 0,
    ) = AppDeathRedelivery.idleVerdict(current, recording, running, stopped, death, day)

    @Test
    fun `delivery needs every positive read`() {
        assertEquals(IdleVerdict.DELIVER, verdict())
    }

    @Test
    fun `each negative or unknown read ends in no delivery, in the design's order`() {
        assertEquals(IdleVerdict.SUPERSEDED, verdict(current = false, recording = true, running = true, stopped = true))
        assertEquals(IdleVerdict.RECORDING, verdict(recording = true, running = true, stopped = true))
        assertEquals(IdleVerdict.PROC_UNREADABLE, verdict(running = null, stopped = true))
        assertEquals(IdleVerdict.RUNNING, verdict(running = true, stopped = true))
        assertEquals(IdleVerdict.STOPPED, verdict(stopped = true))
        assertEquals(IdleVerdict.STOPPED_UNKNOWN, verdict(stopped = null))
    }

    @Test
    fun `the caps are three per death and twelve in any rolling 24 hours`() {
        assertEquals(IdleVerdict.DELIVER, verdict(death = 2, day = 11))
        assertEquals(IdleVerdict.CAP_DEATH, verdict(death = 3))
        assertEquals(IdleVerdict.CAP_DAY, verdict(day = 12))
    }

    @Test
    fun `the waits are 5 then 30 minutes and the third unanswered delivery ends the death`() {
        assertEquals(5 * 60_000L, AppDeathRedelivery.idleGapAfterMs(1))
        assertEquals(30 * 60_000L, AppDeathRedelivery.idleGapAfterMs(2))
        assertNull(AppDeathRedelivery.idleGapAfterMs(3))
    }

    @Test
    fun `the first look is after more than the 11 seconds Android needs to restart the keep-alive`() {
        assertEquals(30_000L, AppDeathRedelivery.IDLE_RETURN_MS)
    }
}
