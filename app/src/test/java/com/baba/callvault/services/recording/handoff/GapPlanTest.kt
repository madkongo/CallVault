package com.baba.callvault.services.recording.handoff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 slice (d): where a gap lands in the encoder's input, and the first gap's length from one clock. */
class GapPlanTest {
    private fun GapPlan.shape(readStart: Long, frames: Int) = split(readStart, frames).map { (if (it.gap) "G" else "N") + it.frames }

    @Test
    fun `no gap is one normal segment`() = assertEquals(listOf("N100"), GapPlan().shape(0, 100))

    @Test
    fun `the first gap starts at the first frame of the next read that returns data, counted from that read's first byte`() {
        val p = GapPlan(); p.markNext(40)
        assertEquals(listOf("G40", "N60"), p.shape(1_000, 100)) // the gap's zeros were the first 40 frames of this read
        assertEquals(listOf("N100"), p.shape(1_100, 100))
    }

    @Test
    fun `a gap longer than a read continues across reads`() {
        val p = GapPlan(); p.markNext(250)
        assertEquals(listOf("G100"), p.shape(0, 100)); assertEquals(listOf("G100"), p.shape(100, 100)); assertEquals(listOf("G50", "N50"), p.shape(200, 100))
        assertEquals(1, p.done.size)
    }

    @Test
    fun `a mid-stream gap is exact - relative to the stream's output, made absolute once the first gap is done`() {
        val p = GapPlan(); p.markNext(40)
        p.markAtStream(30, 10) // after 30 frames of the stream's output: absolute 40 + 30 = 70
        assertEquals(listOf("G40", "N30", "G10", "N20"), p.shape(0, 100))
        assertEquals(listOf(0L to 40L, 70L to 10L), p.done.map { it.startFrame to it.frames })
    }

    @Test
    fun `a mid-stream gap exact with a lot queued in the pipe - it follows frame counts, not read boundaries`() {
        val p = GapPlan(); p.markNext(10); p.markAtStream(5_000, 100)
        var at = 0L; val got = ArrayList<String>()
        repeat(10) { got.addAll(p.shape(at, 1_000)); at += 1_000 }
        val flat = got.joinToString(",")
        assertTrue(flat, flat.contains("N10,G100,N890")) // 10 first-gap frames + 5 000 stream frames = frame 5 010, read 5 starts at 5 000
        assertEquals(2, p.done.size)
    }

    @Test
    fun `absolute gaps in the past or empty requests do nothing odd`() {
        val p = GapPlan(); p.markNext(0); p.markAt(0, 0)
        assertEquals(listOf("N10"), p.shape(0, 10))
    }

    @Test
    fun `L1 - a first gap of 0 frames still fixes where the stream begins, so a mid-stream gap is exact`() {
        val p = GapPlan(); p.markNext(0); p.markAtStream(30, 10)
        assertEquals(listOf("N30", "G10", "N60"), p.shape(0, 100))
        assertEquals(listOf(30L to 10L), p.done.map { it.startFrame to it.frames })
    }
}

class FirstGapTest {
    private val ms = 1_000_000L

    @Test fun `a measured gap in range is the gap`() = FirstGap.of(5_000 * ms, true, 4_000 * ms, 6_000 * ms).let { assertEquals(1_000L, it.ms); assertEquals(FirstGap.Clock.MEASURED, it.clock) }

    @Test fun `a negative gap is zero and says so`() = FirstGap.of(3_000 * ms, true, 4_000 * ms, 6_000 * ms).let { assertEquals(0L, it.ms); assertEquals(FirstGap.Clock.NEGATIVE, it.clock) }

    @Test fun `a gap above 30 s uses the app's own upper bound, untrusted`() = FirstGap.of(60_000 * ms, true, 4_000 * ms, 9_000 * ms).let { assertEquals(5_000L, it.ms); assertEquals(FirstGap.Clock.UNTRUSTED, it.clock) }

    @Test fun `an unmeasured first frame uses the app's upper bound, untrusted`() = FirstGap.of(5_000 * ms, false, 4_000 * ms, 7_000 * ms).let { assertEquals(3_000L, it.ms); assertEquals(FirstGap.Clock.UNTRUSTED, it.clock) }
}
