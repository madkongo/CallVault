/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** W3-G06 §2.6 / §8: the 45 s bound runs from the last step boundary; a launch that keeps crossing boundaries is never cut. */
class LaunchProgressWatchTest {

    private var now = 1_000_000L
    private val budget = 45_000L

    @Before
    fun setUp() {
        LaunchProgress.clock = { now }
    }

    @After
    fun tearDown() {
        LaunchProgress.clock = { android.os.SystemClock.elapsedRealtime() }
    }

    @Test
    fun `no boundary for 45 s is a wedge`() {
        val since = now
        now += budget
        assertFalse(LaunchProgress.wedged(since, budget))
        now += 1
        assertTrue(LaunchProgress.wedged(since, budget))
    }

    @Test
    fun `boundaries that keep coming are never cut, however long the launch`() {
        val since = now
        repeat(20) {
            now += 30_000L
            LaunchProgress.stamp("step $it")
            assertFalse(LaunchProgress.wedged(since, budget))
        }
    }

    @Test
    fun `a stamp from before the waiter began does not shorten its bound`() {
        LaunchProgress.stamp("old run")
        now += 100_000L
        val since = now
        now += 10_000L
        assertFalse(LaunchProgress.wedged(since, budget))
    }

    @Test
    fun `every launch step constant is below 45 s`() {
        for (name in listOf("SHELL_READY_TIMEOUT_MS", "POLL_INTERVAL_MS", "POLL_PROGRESS_TICK_MS")) {
            val f = RecorderServerLauncher::class.java.getDeclaredField(name).apply { isAccessible = true }
            val v = f.get(null) as Long
            assertTrue("$name=$v", v < budget)
        }
        assertTrue(RecorderBackend.NON_CALL_JOIN_QUIET_MS <= budget)
    }
}
