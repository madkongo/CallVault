/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.HandoverWait.Result
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoverWaitTest {
    private var t = 0L
    private val sleeps = mutableListOf<Long>()
    private fun await(inFlight: () -> Boolean, connected: () -> Boolean = { false }, stopped: () -> Boolean = { false }, budget: Long = 1_000L) =
        HandoverWait.await(inFlight, connected, stopped, { t }, { t += it; sleeps += it }, budget)

    @After fun reset() { SideloadHandover.install(null); SideloadHandover.launcherDone() }

    @Test fun `nothing in flight is NONE at once, no wait`() {
        assertEquals(Result.NONE, await({ false }))
        assertTrue(sleeps.isEmpty())
    }

    @Test fun `an in-flight hand-over that arms ends CONNECTED`() {
        var polls = 0
        assertEquals(Result.CONNECTED, await({ true }, connected = { ++polls > 3 }))
    }

    @Test fun `the call's STOP ends the wait at once`() {
        var polls = 0
        assertEquals(Result.STOPPED, await({ true }, stopped = { ++polls > 2 }))
    }

    @Test fun `a hand-over that never arms ends at its budget, never longer`() {
        assertEquals(Result.BUDGET, await({ true }, budget = 1_000L))
        assertTrue(t in 1_000L..1_100L)
    }

    @Test fun `a hand-over that ends without arming releases the waiter at the next look`() {
        var flight = true
        var n = 0
        assertEquals(Result.NONE, await({ if (++n > 2) flight = false; flight }))
    }

    @Test fun `the budget covers the runner's real longest pass, so the launcher never stops waiting mid-swap`() {
        val stages = SideloadHandoverRunner.RECHECK_MS + SideloadHandoverRunner.LEVEL_BOUND_MS + SideloadHandoverRunner.TRANSACT_BOUND_MS +
            SideloadHandoverRunner.ARRIVE_WAIT_MS + SideloadHandoverRunner.SWAP_WAIT_MS
        assertEquals(stages, SideloadHandoverRunner.MAX_IN_FLIGHT_MS)
        assertTrue("budget ${HandoverWait.BUDGET_MS} >= runner max ${SideloadHandoverRunner.MAX_IN_FLIGHT_MS}", HandoverWait.BUDGET_MS >= SideloadHandoverRunner.MAX_IN_FLIGHT_MS)
        assertEquals(19_000L, HandoverWait.BUDGET_MS)
    }

    @Test fun `the launcher's withdraw sets the live flag and cancels a pending hand-over only`() {
        assertFalse(SideloadHandover.launcherAboutToKill())
        assertTrue(SideloadHandover.launcherLive)
        SideloadHandover.launcherDone()
        assertFalse(SideloadHandover.launcherLive)
        RespawnHandshake.shared.expect("ab".repeat(16), RespawnHandshake.Kind.HANDOVER)
        val r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by NoDeps {})
        SideloadHandover.install(r)
        assertTrue(SideloadHandover.launcherAboutToKill())
        assertFalse(RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
        assertFalse("a mic heal's ask is never touched", RespawnHandshake.shared.cancel(RespawnHandshake.Kind.HANDOVER))
    }

    private object NoDeps : SideloadHandoverRunner.Deps {
        override fun snapshot() = error("unused")
        override fun loadTries(stalePid: Int, staleStartTicks: Long) = error("unused")
        override fun saveTries(t: SideloadHandoverPolicy.Tries) = Unit
        override fun phase() = CallPhase.Phase.NONE
        override fun staleBusy(): Boolean? = null
        override fun newNonce() = ""
        override fun ask(installedApk: String, nonce: String) = SideloadHandoverRunner.Answer.NoAnswer
        override fun successorArrived() = false
        override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean) = false
        override fun nowElapsed() = 0L
        override fun writeMark(stage: SideloadHandoverRunner.Stage) = Unit
        override fun log(event: SideloadHandoverRunner.Event) = Unit
    }
}
