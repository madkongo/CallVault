/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G06-C (#212, design §3.1): the decision table of the reused-connection probe, and the latency claim, proved on a virtual clock
 * (never a wall clock: this Mac runs at load 15-50). The claim: no wait is added before capture starts; a live reused connection
 * costs the one probe it always cost, and a dead one costs the probe's cap, not the 6 s shell wait.
 */
class ReusedConnectionProbeTest {

    /**
     * A virtual clock the fake probe and reconnect advance by what the real ones cost. [latencies] is how long the link takes to
     * answer the 1st, 2nd... probe (NEVER = silent); a probe answers only if its latency fits the cap the code gave it, and costs
     * the smaller of the two, as the real capped probe does.
     */
    private class Sim(val latencies: List<Long>, val reconnectOk: Boolean = true, val stopped: Boolean = false) {
        var now = 0L
        var probes = 0
        var reconnects = 0
        var deadSaid = 0
        val order = mutableListOf<String>()

        fun probe(capMs: Long): Boolean {
            val latency = latencies[minOf(probes, latencies.size - 1)]
            probes++; order += "probe"
            now += minOf(latency, capMs)
            return latency <= capMs
        }

        fun run(reused: Boolean): ReusedConnectionProbe.Next = ReusedConnectionProbe.next(
            reused = reused,
            probe = ::probe,
            reconnect = { reconnects++; order += "reconnect"; now += SETTLE_MS; reconnectOk },
            stopped = { stopped },
            onDead = { deadSaid++; order += "say" },
        )
    }

    private fun live() = Sim(listOf(OK_MS))
    private fun dead(reconnectOk: Boolean = true, stopped: Boolean = false) = Sim(listOf(NEVER), reconnectOk, stopped)

    @Test
    fun `a fresh connection is not probed and costs nothing here`() {
        val s = dead()
        assertEquals(ReusedConnectionProbe.Next.WAIT_FOR_SHELL, s.run(reused = false))
        assertEquals(0, s.probes)
        assertEquals(0L, s.now)
    }

    @Test
    fun `a reused connection that answers skips the shell wait for the price of one probe`() {
        val s = live()
        assertEquals(ReusedConnectionProbe.Next.SHELL_READY, s.run(reused = true))
        assertEquals(1, s.probes)
        assertEquals(0, s.reconnects)
        assertEquals(0, s.deadSaid)
        assertEquals("one probe, never more than its cap", OK_MS, s.now)
        assertEquals(true, s.now <= CAP_MS)
    }

    @Test
    fun `a dead reused connection reconnects in the same attempt after one capped probe`() {
        val s = dead()
        assertEquals(ReusedConnectionProbe.Next.WAIT_FOR_SHELL, s.run(reused = true))
        assertEquals(listOf("probe", "say", "reconnect"), s.order)
        assertEquals("the pinned worst case: one capped probe plus the settle", CAP_MS + SETTLE_MS, s.now)
        assertEquals(4_000L, s.now)
    }

    @Test
    fun `a link that misses the one 1_5 s probe is reconnected, with no second probe`() {
        // Would answer 1.4 s into a second probe; the design (W3-G06 3.1) makes one probe only, so it is reconnected now.
        val s = Sim(listOf(NEVER, 1_400L))
        assertEquals(ReusedConnectionProbe.Next.WAIT_FOR_SHELL, s.run(reused = true))
        assertEquals(1, s.probes)
        assertEquals(1, s.reconnects)
        assertEquals(1, s.deadSaid)
        assertEquals(CAP_MS + SETTLE_MS, s.now)
        assertEquals(true, CAP_MS + 1_400L < OLD_SHELL_WAIT_MS)
    }

    @Test
    fun `no path sleeps - the best of three runs of each path returns far inside any sleep that would be a regression`() {
        // Mutation-checked: a Thread.sleep of 500 ms or 2500 ms on any path makes every run slow, so the best run fails the bound.
        val paths = listOf(live(), dead(), dead(stopped = true))
        for (template in paths) {
            val best = (1..3).minOf {
                val s = Sim(template.latencies, stopped = template.stopped)
                val t0 = System.nanoTime()
                s.run(reused = true)
                (System.nanoTime() - t0) / 1_000_000
            }
            assertEquals("added wait was $best ms", true, best < NO_SLEEP_BOUND_MS)
        }
    }

    @Test
    fun `a stop after the dead probe skips the reconnect`() {
        val s = dead(stopped = true)
        s.run(reused = true)
        assertEquals(1, s.probes)
        assertEquals(0, s.reconnects)
    }

    @Test
    fun `the dead path is faster than the shell wait it replaces`() {
        // Before: the whole 6 s shell wait failed, THEN the next attempt reconnected (and settled).
        val before = OLD_SHELL_WAIT_MS + SETTLE_MS
        val s = dead()
        s.run(reused = true)
        assertEquals(true, s.now < before)
        assertEquals("saves the shell wait less one probe", OLD_SHELL_WAIT_MS - CAP_MS, before - s.now)
    }

    @Test
    fun `a reconnect that gives no connection counts the attempt as not connected`() {
        val s = dead(reconnectOk = false)
        assertEquals(ReusedConnectionProbe.Next.NOT_CONNECTED, s.run(reused = true))
        assertEquals(1, s.reconnects)
    }

    @Test
    fun `a stop after the dead probe reconnects nothing and says nothing`() {
        val s = dead(stopped = true)
        assertEquals(ReusedConnectionProbe.Next.STOPPED, s.run(reused = true))
        assertEquals(0, s.reconnects)
        assertEquals(0, s.deadSaid)
        assertEquals(CAP_MS, s.now)
    }

    @Test
    fun `a stop with a live probe still goes on, the launcher asks the stop at its own boundaries`() {
        val s = Sim(listOf(OK_MS), stopped = true)
        assertEquals(ReusedConnectionProbe.Next.SHELL_READY, s.run(reused = true))
    }

    private companion object {
        const val OK_MS = 40L
        const val CAP_MS = 1_500L
        const val SETTLE_MS = 2_500L
        const val OLD_SHELL_WAIT_MS = 6_000L
        const val NEVER = Long.MAX_VALUE
        const val NO_SLEEP_BOUND_MS = 100L
    }
}
