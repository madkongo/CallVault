package com.baba.callvault.integrations.scrcpy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #432 (N2-057): the scrcpy timeline squashes only the user's paused time, never a real gap or a delivery stall. */
class ScrcpyTimelineTest {

    @Test
    fun `a delivery stall followed by a burst keeps the stream's own spacing`() {
        val t = ScrcpyTimeline()
        assertEquals(0L, t.ptsUs(1_000_000L, 0L))
        assertEquals(20_000L, t.ptsUs(1_020_000L, 20_000_000L))
        // 600 ms stall, then three packets at once
        assertEquals(40_000L, t.ptsUs(1_040_000L, 620_000_000L))
        assertEquals(60_000L, t.ptsUs(1_060_000L, 620_000_100L))
        assertEquals(80_000L, t.ptsUs(1_080_000L, 620_000_200L))
    }

    @Test
    fun `a real gap in the stream is kept, not squashed to 25 ms`() {
        val t = ScrcpyTimeline()
        t.ptsUs(0L, 0L)
        assertEquals(2_000_000L, t.ptsUs(2_000_000L, 2_000_000_000L))
    }

    @Test
    fun `only the paused time is taken out`() {
        var paused = 0L
        val t = ScrcpyTimeline { paused }
        t.ptsUs(0L, 0L)
        assertEquals(20_000L, t.ptsUs(20_000L, 20_000_000L))
        paused = 5_000_000_000L // 5 s paused, packets dropped meanwhile
        assertEquals(40_000L, t.ptsUs(5_040_000L, 5_040_000_000L))
    }

    @Test
    fun `a stream whose PTS does not advance falls back to arrival time and stays strictly increasing`() {
        val t = ScrcpyTimeline()
        t.ptsUs(100L, 0L)
        val a = t.ptsUs(100L, 20_000_000L)
        val b = t.ptsUs(100L, 20_000_000L)
        assertEquals(20_000L, a)
        assertTrue(b > a)
    }
}
