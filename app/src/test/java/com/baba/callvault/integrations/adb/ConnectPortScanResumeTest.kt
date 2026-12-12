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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * BabApps item 143: a loopback search that ran out of its time budget was recorded as "found nothing" and not
 * repeated, so a Wireless-debugging port in the unasked part (23,454 of 28,231 asked at 14:19, then 716, then 62)
 * was never found. A cut-short search must resume where it stopped.
 */
class ConnectPortScanResumeTest {

    private fun result(port: Int? = null, probed: Int, incomplete: Boolean, nextIndex: Int) = ConnectPortScan.Result(
        port = port, probed = probed, open = 0, plainAdbPorts = emptyList(), tookMs = 5_000, incomplete = incomplete, nextIndex = nextIndex,
    )

    private val ports = IntArray(1_000) { 40_000 + it }

    @Test
    fun `a first search starts from the full list`() {
        val plan = ConnectPortScanResume().plan("wifi-1", ports)
        assertEquals(1, plan.pass)
        assertFalse(plan.resumed)
        assertEquals(ports.size, plan.ports.size)
    }

    @Test
    fun `a cut-short search resumes at the ports it did not ask, a little before to re-ask the in-flight ones`() {
        val resume = ConnectPortScanResume()
        val first = resume.plan("wifi-1", ports)
        val outcome = resume.record("wifi-1", first, result(probed = 600, incomplete = true, nextIndex = 600))
        assertTrue(outcome is ConnectPortScanResume.Outcome.Cut)
        val second = resume.plan("wifi-1", ports)
        assertTrue(second.resumed)
        assertEquals(2, second.pass)
        assertEquals(ports.size - (600 - ConnectPortScanResume.REASK_WINDOW), second.ports.size)
        assertEquals(40_000 + 600 - ConnectPortScanResume.REASK_WINDOW, second.ports.first())
        assertEquals(ports.last(), second.ports.last())
    }

    @Test
    fun `a search that asked every port and found none is a real miss and carries nothing over`() {
        val resume = ConnectPortScanResume()
        val plan = resume.plan("wifi-1", ports)
        assertEquals(ConnectPortScanResume.Outcome.Missed, resume.record("wifi-1", plan, result(probed = 1_000, incomplete = false, nextIndex = 1_000)))
        assertFalse(resume.plan("wifi-1", ports).resumed)
    }

    @Test
    fun `a found port clears the carry-over`() {
        val resume = ConnectPortScanResume()
        val plan = resume.plan("wifi-1", ports)
        resume.record("wifi-1", plan, result(probed = 300, incomplete = true, nextIndex = 300))
        val second = resume.plan("wifi-1", ports)
        assertEquals(ConnectPortScanResume.Outcome.Found, resume.record("wifi-1", second, result(port = 40_555, probed = 100, incomplete = false, nextIndex = 100)))
        assertFalse(resume.plan("wifi-1", ports).resumed)
    }

    @Test
    fun `another Wi-Fi session starts over`() {
        val resume = ConnectPortScanResume()
        val plan = resume.plan("wifi-1", ports)
        resume.record("wifi-1", plan, result(probed = 300, incomplete = true, nextIndex = 300))
        val other = resume.plan("wifi-2", ports)
        assertFalse(other.resumed)
        assertEquals(1, other.pass)
        assertEquals(ports.size, other.ports.size)
    }

    @Test
    fun `a Wireless debugging change starts over`() {
        val resume = ConnectPortScanResume()
        val plan = resume.plan("wifi-1", ports)
        resume.record("wifi-1", plan, result(probed = 300, incomplete = true, nextIndex = 300))
        resume.reset()
        assertFalse(resume.plan("wifi-1", ports).resumed)
    }

    @Test
    fun `passes are bounded - a phone too starved to finish ends in a miss, not an endless search`() {
        val resume = ConnectPortScanResume(maxPasses = 3)
        var plan = resume.plan("wifi-1", ports)
        var outcome: ConnectPortScanResume.Outcome? = null
        repeat(3) {
            outcome = resume.record("wifi-1", plan, result(probed = 60, incomplete = true, nextIndex = 60))
            if (outcome is ConnectPortScanResume.Outcome.Cut) plan = resume.plan("wifi-1", ports)
        }
        assertTrue("third cut-short pass gives up: $outcome", outcome is ConnectPortScanResume.Outcome.GaveUp)
        assertEquals(3, (outcome as ConnectPortScanResume.Outcome.GaveUp).pass)
        assertFalse("after giving up the next search is fresh", resume.plan("wifi-1", ports).resumed)
    }

    @Test
    fun `a port in the unasked part is found within a few passes where one pass never reached it`() {
        // One worker, a fake clock that ticks once per look at it: each pass has room for about 250 ports.
        val target = 40_900
        fun pass(resume: ConnectPortScanResume): Int? {
            val plan = resume.plan("wifi-1", ports)
            val tick = AtomicLong(0)
            val scanned = ConnectPortScan.scan(plan.ports, threads = 1, budgetMs = 250, now = { tick.incrementAndGet() }) {
                if (it == target) PortProbe.ADB_TLS else PortProbe.CLOSED
            }
            resume.record("wifi-1", plan, scanned)
            return scanned.port
        }

        val once = pass(ConnectPortScanResume())
        assertNull("a single cut-short pass does not reach the port", once)

        val resume = ConnectPortScanResume()
        var found: Int? = null
        repeat(ConnectPortScanResume.DEFAULT_MAX_PASSES) { if (found == null) found = pass(resume) }
        assertNotNull("resuming reaches it", found)
        assertEquals(target, found)
    }
}
