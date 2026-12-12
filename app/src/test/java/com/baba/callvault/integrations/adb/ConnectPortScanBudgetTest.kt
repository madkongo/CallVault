/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N2-115 (BabApps G04-C): a scan finishes inside its own budget. Each probe is told what is left of it, a probe the deadline
 * clipped is not an answer, and the next pass resumes at the lowest port that got no answer. A fake clock moved by the probes
 * stands in for the time; nothing here waits.
 */
class ConnectPortScanBudgetTest {

    private val ports = IntArray(50) { 40_000 + it }

    /** One worker, a clock the probe moves by [stepMs] per port: the left-over budget is exact. */
    private fun scanWithClock(budgetMs: Long, fullProbeMs: Long, stepMs: Long, answer: (Int) -> PortProbe, seenLeft: MutableList<Long> = mutableListOf()): ConnectPortScan.Result {
        var clock = 0L
        return ConnectPortScan.scanWithin(ports, threads = 1, budgetMs = budgetMs, fullProbeMs = fullProbeMs, now = { clock }) { port, left ->
            seenLeft += left
            clock += stepMs
            answer(port)
        }
    }

    @Test
    fun `every probe is told what is left of the budget, never more`() {
        val seen = mutableListOf<Long>()
        scanWithClock(budgetMs = 100, fullProbeMs = 30, stepMs = 10, answer = { PortProbe.CLOSED }, seenLeft = seen)
        assertEquals(listOf(100L, 90L, 80L, 70L, 60L, 50L, 40L, 30L, 20L, 10L), seen)
    }

    @Test
    fun `a probe the deadline clipped is not an answer, so the scan is incomplete and resumes at that port`() {
        val result = scanWithClock(budgetMs = 100, fullProbeMs = 30, stepMs = 10, answer = { PortProbe.CLOSED })
        // Ports 0..7 had at least 30 ms left (a full probe): answered. Ports 8 and 9 were clipped (20 ms and 10 ms left).
        assertEquals(8, result.resumeFrom)
        assertTrue(result.incomplete)
        assertNull(result.port)
    }

    @Test
    fun `a clipped probe that did find something is an answer`() {
        val result = scanWithClock(budgetMs = 100, fullProbeMs = 30, stepMs = 10, answer = { if (it == 40_008) PortProbe.ADB_TLS else PortProbe.CLOSED })
        assertEquals(40_008, result.port)
        assertFalse(result.incomplete)
    }

    @Test
    fun `a scan whose every probe had a full timeout is complete`() {
        val result = scanWithClock(budgetMs = 10_000, fullProbeMs = 30, stepMs = 10, answer = { PortProbe.CLOSED })
        assertEquals(ports.size, result.resumeFrom)
        assertFalse(result.incomplete)
    }

    @Test
    fun `the next pass asks again the port that was cut short, from the lowest unanswered one`() {
        val resume = ConnectPortScanResume()
        val plan = resume.plan("wifi-1", ports)
        val result = scanWithClock(budgetMs = 100, fullProbeMs = 30, stepMs = 10, answer = { PortProbe.CLOSED })
        resume.record("wifi-1", plan, result)
        val second = resume.plan("wifi-1", ports)
        assertTrue(second.resumed)
        assertEquals(40_008, second.ports.first())
        assertEquals(ports.size - 8, second.ports.size)
    }

    @Test
    fun `a probe that never returns leaves its port unanswered and the scan returns on the budget`() {
        // Two workers: one sticks on the first port for good; the other walks the rest until the budget is spent.
        var clock = 0L
        val stuck = java.util.concurrent.CountDownLatch(1)
        val result = ConnectPortScan.scanWithin(ports, threads = 2, budgetMs = 200, fullProbeMs = 0, now = { synchronized(this) { clock += 1; clock } }) { port, _ ->
            if (port == 40_000) { stuck.await(); PortProbe.CLOSED } else PortProbe.CLOSED
        }
        stuck.countDown()
        assertEquals("the stuck port is the lowest without an answer", 0, result.resumeFrom)
        assertTrue(result.incomplete)
    }
}
