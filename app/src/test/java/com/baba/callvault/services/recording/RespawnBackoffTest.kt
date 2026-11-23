/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RespawnBackoffTest {
    private val min = 60_000L

    @Test
    fun nothing_is_blocked_before_any_attempt() {
        assertFalse(RespawnBackoff().isBlocked(0))
    }

    /** Long.MIN_VALUE - now overflowed to a huge positive wait: the first respawn after a process start was always held off. */
    @Test
    fun no_wait_remains_before_any_attempt_at_any_clock_reading() {
        for (now in listOf(0L, 1L, 100 * min, 5_000_000_000L)) {
            assertEquals("remaining at $now", 0L, RespawnBackoff().remainingMs(now))
            assertFalse(RespawnBackoff().isBlocked(now))
        }
    }

    @Test
    fun any_attempt_blocks_the_next_for_ten_minutes() {
        val b = RespawnBackoff()
        b.noteAttempt(100 * min, cleared = false)
        assertTrue(b.isBlocked(100 * min + 9 * min))
        assertFalse(b.isBlocked(100 * min + 10 * min))
        assertEquals(RespawnBackoff.BASE_MS, b.remainingMs(100 * min))
    }

    @Test
    fun a_failing_attempt_doubles_the_wait_up_to_two_hours() {
        val b = RespawnBackoff()
        var t = 0L
        val waits = mutableListOf<Long>()
        repeat(7) {
            b.noteAttempt(t, cleared = false)
            waits += b.remainingMs(t)
            t += b.remainingMs(t)
        }
        assertEquals(listOf(10L, 20L, 40L, 80L, 120L, 120L, 120L).map { it * min }, waits)
    }

    @Test
    fun a_clean_heal_resets_the_wait() {
        val b = RespawnBackoff()
        b.noteAttempt(0, cleared = false)
        b.noteAttempt(10 * min, cleared = false)
        b.noteAttempt(40 * min, cleared = true)
        b.noteAttempt(100 * min, cleared = false)
        assertEquals(RespawnBackoff.BASE_MS, b.remainingMs(100 * min))
    }
}
