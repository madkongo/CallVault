package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D2 slice (c), R5-M3: lost audio is the deficit beyond the ring, never lateness. 48 kHz, a 19_200-frame ring (400 ms).
 */
class TakeoverLossDetectTest {
    private val rate = 48_000
    private fun ns(ms: Long) = ms * 1_000_000L

    @Test
    fun `a healthy capture reports nothing`() {
        val d = TakeoverLossDetect(rate, 19_200)
        var read = 0L
        for (t in 0..100) { read += 1_920; assertEquals(0L, d.sample(read, ns(t * 40L))) }
    }

    @Test
    fun `a reader that stalls and catches up from a ring that still holds the audio is not a gap (a 300 ms stall)`() {
        val d = TakeoverLossDetect(rate, 19_200)
        d.sample(0L, 0L)
        // no sample for 300 ms: the reader was stalled; then it reads the 300 ms the ring held
        assertEquals(0L, d.sample(14_400L, ns(300)))
        assertEquals(0L, d.sample(14_400L + 1_920L, ns(340)))
    }

    @Test
    fun `audio beyond the ring is reported once, as the growth over the tolerance`() {
        val d = TakeoverLossDetect(rate, 19_200)
        d.sample(0L, 0L)
        // 2 s elapsed, only 66_000 of 96_000 frames arrived: deficit 30_000, tolerance 19_200, lost 10_800
        assertEquals(10_800L, d.sample(66_000L, ns(2_000)))
        assertEquals("the same deficit again is the same loss", 0L, d.sample(66_000L + 1_920L, ns(2_040)))
        // another 10_000 frames go missing
        assertEquals(10_000L, d.sample(105_920L, ns(3_040))) // expected 145_920, read 105_920: deficit 40_000
    }

    @Test
    fun `a loss under 60 ms is held back until it grows`() {
        val d = TakeoverLossDetect(rate, 19_200)
        d.sample(0L, 0L)
        assertEquals(0L, d.sample(48_000L - 19_200L - 1_000L, ns(1_000))) // lost 1_000 frames = 21 ms
        assertEquals(3_000L, d.sample(48_000L - 19_200L - 3_000L, ns(1_000))) // now 62 ms: reported in full
    }

    @Test
    fun `the first sample only sets the origin (start-up latency is not loss)`() {
        val d = TakeoverLossDetect(rate, 4_800)
        assertEquals(0L, d.sample(0L, ns(5_000)))
    }

    @Test
    fun `a tiny ring still tolerates 100 ms`() {
        val d = TakeoverLossDetect(rate, 480)
        d.sample(0L, 0L)
        assertEquals("a 90 ms deficit is within the 100 ms floor", 0L, d.sample(48_000L - 4_320L, ns(1_000)))
    }

    @Test
    fun `M2 - a clock that runs 150 ppm fast against the reads never reports a loss over an hour (drift is not loss)`() {
        val d = TakeoverLossDetect(rate, 19_200)
        var read = 0L; var reported = 0L
        // 40 ms of audio per read; the HAL's clock (ours) runs 150 ppm fast: 40.006 ms of wall time per 40 ms read
        for (i in 0..90_000) { read += 1_920; reported += d.sample(read, i * 40_006_000L) }
        assertEquals("drift alone is not a loss", 0L, reported)
    }

    @Test
    fun `M2 - a real loss after a long, drifting call is still reported in full`() {
        val d = TakeoverLossDetect(rate, 19_200)
        var read = 0L; var reported = 0L; var now = 0L
        for (i in 0..45_000) { read += 1_920; now = i * 40_006_000L; reported += d.sample(read, now) }
        assertEquals(0L, reported)
        // the reader loses one second of audio (the HAL produced it, the ring overran): the clock moves 1 s, the reads do not
        now += 1_000_000_000L; read += 1_920
        reported += d.sample(read, now)
        assertTrue("the second is found: $reported", reported in 24_000L..50_000L)
    }
}
