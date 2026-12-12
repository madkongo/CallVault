package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** No re-take once the call audio has ended or the capture is stopping / suspended: there is nothing left to save. */
class QuietMicStreakBlockedTest {

    private fun QuietMicStreak.feed(count: Int, blocked: Boolean): Int =
        (1..count).count { onChunk(allZero = true, paused = false, blocked = blocked) }

    @Test
    fun `zero chunks while blocked never trigger a re-take`() {
        assertEquals(0, QuietMicStreak(limit = 15).feed(500, blocked = true))
    }

    @Test
    fun `a streak built before the block does not complete during it`() {
        val streak = QuietMicStreak(limit = 15)
        streak.feed(14, blocked = false)
        assertEquals(0, streak.feed(1, blocked = true))
        assertEquals(0, streak.feed(14, blocked = false))
    }

    @Test
    fun `an unblocked quiet mic still re-takes as before`() {
        assertEquals(1, QuietMicStreak(limit = 15).feed(15, blocked = false))
    }

    @Test
    fun `blocked beats a paused-streak immediate re-take`() {
        val streak = QuietMicStreak(limit = 15)
        repeat(20) { streak.onChunk(true, paused = true) }
        assertEquals(0, streak.feed(1, blocked = true))
        assertEquals(0, streak.feed(14, blocked = false))
    }

    @Test
    fun `blocked chunks are not counted as avoided mute re-takes`() {
        val streak = QuietMicStreak(limit = 15)
        streak.feed(100, blocked = true)
        assertEquals(0, streak.avoided)
        assertTrue(streak.onChunk(true, paused = false, blocked = false).not())
    }
}
