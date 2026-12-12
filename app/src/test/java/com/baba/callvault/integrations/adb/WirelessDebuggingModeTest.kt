/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Test

class WirelessDebuggingModeTest {

    @Test
    fun `each choice reads back from the switches it stores`() {
        WirelessDebuggingMode.entries.forEach {
            assertEquals(it, WirelessDebuggingMode.of(it.enforced, it.neverTurnOff, it.duringCalls))
        }
    }

    @Test
    fun `the defaults are only when needed`() {
        assertEquals(WirelessDebuggingMode.WHEN_NEEDED, WirelessDebuggingMode.of(enforced = false, neverTurnOff = false))
    }

    @Test
    fun `the old turn-back-on switch alone is its own choice, not keep on always`() {
        assertEquals(WirelessDebuggingMode.TURN_BACK_ON, WirelessDebuggingMode.of(enforced = true, neverTurnOff = false))
    }

    @Test
    fun `turn back on is offered only while it is the stored choice`() {
        assertEquals(
            listOf(
                WirelessDebuggingMode.WHEN_NEEDED, WirelessDebuggingMode.KEEP_ON,
                WirelessDebuggingMode.KEEP_ON_ALWAYS, WirelessDebuggingMode.DURING_CALLS,
            ),
            WirelessDebuggingMode.offered(current = WirelessDebuggingMode.WHEN_NEEDED),
        )
        assertEquals(
            listOf(
                WirelessDebuggingMode.WHEN_NEEDED, WirelessDebuggingMode.KEEP_ON,
                WirelessDebuggingMode.KEEP_ON_ALWAYS, WirelessDebuggingMode.TURN_BACK_ON, WirelessDebuggingMode.DURING_CALLS,
            ),
            WirelessDebuggingMode.offered(current = WirelessDebuggingMode.TURN_BACK_ON),
        )
    }

    @Test
    fun `the stored switches are unchanged by reading the choice`() {
        assertEquals(true, WirelessDebuggingMode.TURN_BACK_ON.enforced)
        assertEquals(false, WirelessDebuggingMode.TURN_BACK_ON.neverTurnOff)
    }

    @Test
    fun `only during calls rides a third key and writes the two old ones false, so an older build reads when needed`() {
        val m = WirelessDebuggingMode.DURING_CALLS
        assertEquals(true, m.duringCalls)
        assertEquals(WirelessDebuggingMode.WHEN_NEEDED, WirelessDebuggingMode.of(m.enforced, m.neverTurnOff))
        assertEquals(WirelessDebuggingMode.DURING_CALLS, WirelessDebuggingMode.of(enforced = false, neverTurnOff = false, duringCalls = true))
    }

    @Test
    fun `only during calls is offered only where the app can write, or while it is already stored`() {
        assertEquals(
            listOf(WirelessDebuggingMode.WHEN_NEEDED, WirelessDebuggingMode.KEEP_ON, WirelessDebuggingMode.KEEP_ON_ALWAYS),
            WirelessDebuggingMode.offered(current = WirelessDebuggingMode.WHEN_NEEDED, duringCallsAvailable = false),
        )
        assertEquals(
            true,
            WirelessDebuggingMode.offered(current = WirelessDebuggingMode.DURING_CALLS, duringCallsAvailable = false).contains(WirelessDebuggingMode.DURING_CALLS),
        )
    }

    @Test
    fun `no other choice sets the during-calls flag`() {
        assertEquals(listOf(WirelessDebuggingMode.DURING_CALLS), WirelessDebuggingMode.entries.filter { it.duringCalls })
    }
}
