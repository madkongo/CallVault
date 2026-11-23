package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The call app's own mute zeroes the mic for as long as it lasts; that is not a silencing to re-take from. */
class QuietMicStreakMuteTest {

    private fun QuietMicStreak.feed(count: Int, muted: Boolean, allZero: Boolean = true): Int =
        (1..count).count { onChunk(allZero, paused = false, muted = muted) }

    @Test
    fun `zero chunks while the mic is muted never trigger a re-take`() {
        val streak = QuietMicStreak(limit = 15)
        assertEquals(0, streak.feed(1_000, muted = true))
    }

    @Test
    fun `a streak built before the mute does not complete during it`() {
        val streak = QuietMicStreak(limit = 15)
        streak.feed(10, muted = false)
        assertEquals(0, streak.feed(50, muted = true))
        // and it starts again after the unmute: 14 quiet chunks are still not enough
        assertEquals(0, streak.feed(14, muted = false))
        assertTrue(streak.onChunk(allZero = true, paused = false, muted = false))
    }

    @Test
    fun `unmuting resets the counter to zero`() {
        val streak = QuietMicStreak(limit = 15)
        streak.feed(14, muted = true)
        assertEquals(0, streak.feed(14, muted = false))
    }

    @Test
    fun `zero chunks that are not muted still re-take as before`() {
        val streak = QuietMicStreak(limit = 15)
        assertEquals(1, streak.feed(15, muted = false))
    }

    @Test
    fun `a mute at the resume stops the immediate re-take after a pause on a dead mic`() {
        val streak = QuietMicStreak(limit = 15)
        (1..20).forEach { streak.onChunk(true, paused = true, muted = true) }
        assertFalse(streak.onChunk(true, paused = false, muted = true))
        assertEquals(0, streak.feed(14, muted = false))
    }

    @Test
    fun `counts the re-takes the mute avoided, one per full streak`() {
        val streak = QuietMicStreak(limit = 15)
        streak.feed(46, muted = true)
        assertEquals(3, streak.avoided)
    }
}
