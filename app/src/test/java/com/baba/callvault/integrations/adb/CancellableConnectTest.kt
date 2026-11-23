/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.integrations.adb.ConnectBeforeEnable.Step
import com.baba.callvault.services.recording.PairingProbe
import com.baba.callvault.services.recording.RewarmDecisions
import com.baba.callvault.services.recording.RewarmGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CancellableConnectTest {
    private val calls = ArrayList<String>()

    private fun run(cancelAt: Set<Int>, found: Boolean = true, connects: Boolean = true): Step {
        var checks = 0
        return ConnectBeforeEnable.runCancellable(
            isCancelled = { checks++; checks in cancelAt },
            look = { calls += "look"; if (found) 7 else null },
            connect = { calls += "connect"; connects },
            settle = { calls += "settle" },
            finish = { calls += "finish" },
        )
    }

    @Test
    fun `nothing cancelled runs every step`() {
        assertEquals(Step.CONNECTED, run(emptySet()))
        assertEquals(listOf("look", "connect", "settle", "finish"), calls)
    }

    @Test
    fun `a cancel between the look and the connect never connects`() {
        assertEquals(Step.CANCELLED_BEFORE_CONNECT, run(setOf(1)))
        assertEquals(listOf("look"), calls)
    }

    @Test
    fun `a cancel after the connect skips the settle sleep and the grant step but keeps the connection`() {
        assertEquals(Step.CONNECTED_CANCELLED, run(setOf(2)))
        assertEquals(listOf("look", "connect"), calls)
    }

    @Test
    fun `a cancel after the settle skips the finishing step`() {
        assertEquals(Step.CONNECTED_CANCELLED, run(setOf(3)))
        assertEquals(listOf("look", "connect", "settle"), calls)
    }

    @Test
    fun `a miss or a refused connect is reported as it is`() {
        assertEquals(Step.LOOK_MISS, run(emptySet(), found = false))
        assertEquals(Step.CONNECT_FAILED, run(emptySet(), connects = false))
    }

    @Test
    fun `only a probe that connected asks for an immediate relaunch`() {
        assertTrue(RewarmDecisions.forceRelaunchAfterProbe(PairingProbe.Result.CONNECTED))
        for (r in PairingProbe.Result.values().filter { it != PairingProbe.Result.CONNECTED }) {
            assertFalse("$r", RewarmDecisions.forceRelaunchAfterProbe(r))
        }
    }

    @Test
    fun `the throttle that the probe's own slot started does not swallow a forced relaunch`() {
        val gate = RewarmGate(stuckAfterMs = 90_000L, throttleMs = 20_000L)
        assertTrue(gate.tryEnter(1_000L, force = false)) // the probe's slot
        assertFalse("while the slot is in flight an unforced request is refused", gate.tryEnter(2_000L, force = false))
        gate.leave()
        assertFalse("after the slot, the 20 s throttle still refuses an unforced request", gate.tryEnter(3_000L, force = false))
        assertTrue("a forced one gets in", gate.tryEnter(3_000L, force = true))
    }
}
