/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * rf/g04-e2 round 2, general H2 (owner rule: only undo switches we set): when adbd already listens on a tcp port (the user's `adb tcpip`, a
 * Shizuku fork's TCP mode, a ROM tool) the hop never fires `tcpip:` over it and never closes it. It connects over that listener, which is
 * a key-authenticated connect all the same, or it skips with a told reason.
 */
class PairingExistingListenerTest {

    private fun hop(via: PairingHop.Via, setup: ScriptSteps.() -> Unit): Triple<PairingHop.Outcome, ScriptSteps, MemClock> {
        val clock = MemClock()
        val steps = ScriptSteps(clock).apply { foreign = true; truth = ArrayDeque(listOf(PairingRead.Found(1_000_300L))); setup() }
        val out = runBlocking { PairingHop.run(via, PairingRead.Found(100L), steps, clock) }
        return Triple(out, steps, clock)
    }

    @Test
    fun anExistingListenerIsNeitherReplacedNorClosed() {
        val (out, s, clock) = hop(PairingHop.Via.CALL_END) {}
        assertFalse("no tcpip over someone else's port", s.calls.contains("fire"))
        assertFalse("no usb: over someone else's listener", s.calls.contains("close"))
        assertEquals("no marker: nothing of ours is open", HopStage.NONE, clock.mk.stage)
        assertEquals("the clock moved over that listener", PairingHop.Outcome.Done(moved = true), out)
        assertEquals(1_000_300L, clock.last)
        assertTrue(s.said.any { it.contains("already") })
    }

    @Test
    fun theAlarmTriggerSwitchesWirelessDebuggingOnFirstBecauseAdbdIsDownThenUsesTheListener() {
        // Round 3 (L1): the port setting outlives adbd, so at the alarm the listener is only believed after adbd is up; it is still never replaced.
        val (_, s, _) = hop(PairingHop.Via.ALARM) {}
        assertTrue(s.calls.indexOf("wd") in 0 until s.calls.indexOf("connect"))
        assertTrue(s.calls.contains("release-wd"))
        assertFalse(s.calls.contains("fire"))
    }

    @Test
    fun aListenerThatCannotBeReachedSkipsWithATypedFailureAndFiresNothing() {
        val (out, s, clock) = hop(PairingHop.Via.CALL_END) { listenerAfterMs = Long.MAX_VALUE }
        assertEquals(PairingHop.Outcome.Failed(PairingHop.FailCode.EXISTING_LISTENER), out)
        assertFalse(s.calls.contains("fire"))
        assertFalse(s.calls.contains("close"))
        assertEquals(HopStage.NONE, clock.mk.stage)
        assertTrue("bounded: a listener that is there answers at once", s.nowMs <= 5_000L)
    }

    @Test
    fun noListenerMeansTheOrdinaryHopRuns() {
        val clock = MemClock()
        val steps = ScriptSteps(clock).apply { truth = ArrayDeque(listOf(PairingRead.Found(1_000_300L))) }
        runBlocking { PairingHop.run(PairingHop.Via.CALL_END, PairingRead.Found(100L), steps, clock) }
        assertTrue(steps.calls.contains("fire"))
        assertTrue(steps.calls.contains("close"))
    }
}
