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
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps item 143: the keep-alive retried "no connect service" about 330 times in 5.5 hours. */
class ConnectServiceBackoffTest {

    private val free = 3
    private val base = 120_000L
    private val cap = 600_000L

    private fun backoff() = ConnectServiceBackoff(freeAttempts = free, baseMs = base, capMs = cap)

    @Test
    fun `the first failures do not slow anything down`() {
        val b = backoff()
        repeat(free) { b.recordNoService(nowMs = 1_000L * it) }
        assertTrue(b.check(nowMs = 5_000L).allowed)
    }

    @Test
    fun `after the free attempts the next try waits the base delay`() {
        val b = backoff()
        repeat(free + 1) { b.recordNoService(nowMs = 10_000L) }
        val early = b.check(nowMs = 10_000L + base - 1)
        assertFalse(early.allowed)
        assertEquals(1L, early.retryInMs)
        assertEquals(free + 1, early.streak)
        assertTrue(b.check(nowMs = 10_000L + base).allowed)
    }

    @Test
    fun `each further failure doubles the wait, up to the cap`() {
        val b = backoff()
        repeat(free + 1) { b.recordNoService(0L) }
        b.recordNoService(0L) // free + 2 failures: twice the base
        assertFalse(b.check(base * 2 - 1).allowed)
        assertTrue(b.check(base * 2).allowed)
        repeat(10) { b.recordNoService(0L) }
        assertFalse(b.check(cap - 1).allowed)
        assertTrue("capped", b.check(cap).allowed)
    }

    @Test
    fun `a Wi-Fi or Wireless debugging change starts over at once`() {
        val b = backoff()
        repeat(free + 2) { b.recordNoService(0L) }
        assertFalse(b.check(1L).allowed)
        assertTrue("reports that a backoff was in force", b.reset())
        assertTrue(b.check(1L).allowed)
        assertFalse("nothing to report the second time", b.reset())
    }

    @Test
    fun `a connection ends it`() {
        val b = backoff()
        repeat(free + 2) { b.recordNoService(0L) }
        assertTrue(b.recordConnected())
        assertTrue(b.check(1L).allowed)
        assertFalse(b.noServiceRepeated())
    }

    @Test
    fun `the notice waits for a repeat, not a single miss`() {
        val b = backoff()
        b.recordNoService(0L)
        assertFalse(b.noServiceRepeated())
        b.recordNoService(0L)
        assertTrue(b.noServiceRepeated())
    }

    @Test
    fun `short runs that end in a connection never report a backoff`() {
        val b = backoff()
        b.recordNoService(0L)
        assertFalse(b.recordConnected())
    }
}
