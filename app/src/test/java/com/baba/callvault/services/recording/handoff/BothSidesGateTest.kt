package com.baba.callvault.services.recording.handoff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 slice (e), D-7: part 2 is held to part 1's standard, no stricter. 48 kHz; windows of 100 ms. */
class BothSidesGateTest {
    private val rate = 48_000
    private class Clock(var t: Long = 0L)

    /** [ms] of audio: channel levels [l] and [r] (0 = exact zero), the right channel a quarter period later (a different talker). */
    private fun stereo(ms: Int, l: Int, r: Int, identical: Boolean = false): ByteArray {
        val frames = rate * ms / 1000
        val out = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val sl = if ((i / 50) % 2 == 0) l else -l
            val sr = if (identical) sl else if (((i + 25) / 50) % 2 == 0) r else -r
            out[4 * i] = sl.toByte(); out[4 * i + 1] = (sl shr 8).toByte(); out[4 * i + 2] = sr.toByte(); out[4 * i + 3] = (sr shr 8).toByte()
        }
        return out
    }

    private fun mono(ms: Int, level: Int): ByteArray {
        val frames = rate * ms / 1000
        val out = ByteArray(frames * 2)
        for (i in 0 until frames) { val s = if ((i / 50) % 2 == 0) level else -level; out[2 * i] = s.toByte(); out[2 * i + 1] = (s shr 8).toByte() }
        return out
    }

    private fun gate(ref: CaptureShape, channels: Int = 2, clock: Clock = Clock(), zeros: MutableList<Pair<Int, Long>> = ArrayList()) =
        BothSidesGate(channels, rate, ref, { clock.t }, { c, ms -> zeros += c to ms })

    private fun BothSidesGate.feed(pcm: ByteArray, state: CountState = CountState.COUNT, clock: Clock? = null, stepMs: Int = 100) {
        val chunk = rate * stepMs / 1000 * 4 // 100 ms of stereo; a multiple of the mono frame too
        var i = 0
        while (i < pcm.size) {
            val n = minOf(chunk, pcm.size - i)
            accept(pcm.copyOfRange(i, i + n), n, state)
            clock?.let { it.t += stepMs }
            i += n
        }
    }

    @Test(timeout = 30_000)
    fun `reference SEPARATED - a separated part 2 with both sides passes, and the shape is proven`() {
        val g = gate(CaptureShape.SEPARATED); g.feed(stereo(4_000, 8_000, 2_000))
        assertEquals(GateVerdict.Pass(shapeProven = true), g.verdict())
    }

    @Test(timeout = 30_000)
    fun `reference SEPARATED - a mixed part 2 is a shape change and fails`() {
        val g = gate(CaptureShape.SEPARATED); g.feed(stereo(4_000, 5_000, 5_000, identical = true))
        assertEquals(GateVerdict.Fail(GateFail.SHAPE_CHANGED_TO_MIXED), g.verdict())
    }

    @Test(timeout = 30_000)
    fun `reference SEPARATED - a mono part 2 can never show separated, so it fails at once`() {
        val g = gate(CaptureShape.SEPARATED, channels = 1); g.feed(mono(2_500, 4_000))
        assertEquals(GateVerdict.Fail(GateFail.SHAPE_CHANGED_TO_MONO), g.verdict())
    }

    @Test(timeout = 30_000)
    fun `reference SEPARATED - a shape still unknown at the cap, both sides non-zero, passes as unproven`() {
        val clock = Clock(); val g = gate(CaptureShape.SEPARATED, clock = clock)
        g.feed(stereo(2_500, 8_000, 2_000), clock = clock) // 2.5 s: levels met, shape (3 s) not yet knowable
        assertEquals(GateVerdict.Pending, g.verdict())
        clock.t = TakeoverThresholds.GATE_CAP_MS
        g.feed(stereo(100, 8_000, 2_000), clock = clock)
        assertEquals(GateVerdict.Pass(shapeProven = false), g.verdict())
    }

    @Test(timeout = 30_000)
    fun `reference MIXED - a mixed, a mono and a separated part 2 all pass on the level rule`() {
        for ((ch, pcm) in listOf(2 to stereo(2_500, 5_000, 5_000, identical = true), 1 to mono(2_500, 5_000), 2 to stereo(2_500, 8_000, 2_000))) {
            val g = gate(CaptureShape.MIXED, channels = ch); g.feed(pcm)
            assertTrue("$ch ch", g.verdict() is GateVerdict.Pass)
        }
    }

    @Test(timeout = 30_000)
    fun `reference MONO and no reference - the level rule only`() {
        for (ref in listOf(CaptureShape.MONO, CaptureShape.UNKNOWN)) {
            val g = gate(ref); g.feed(stereo(2_500, 5_000, 5_000, identical = true)); assertTrue(g.verdict() is GateVerdict.Pass)
        }
    }

    @Test(timeout = 30_000)
    fun `one channel at exact zero is SIDES_ZERO under every reference, and both zero too`() {
        for (ref in CaptureShape.entries) {
            val one = gate(ref); one.feed(stereo(2_500, 8_000, 0))
            assertEquals(ref.name, GateVerdict.Fail(GateFail.SIDES_ZERO, 1), one.verdict())
            val dead = gate(ref); dead.feed(stereo(2_500, 0, 0))
            assertTrue(ref.name, (dead.verdict() as GateVerdict.Fail).code == GateFail.SIDES_ZERO)
        }
    }

    @Test(timeout = 30_000)
    fun `muted and held windows are not counted, so a call on hold does not pass on nothing`() {
        val clock = Clock(); val g = gate(CaptureShape.MIXED, clock = clock)
        g.feed(stereo(5_000, 0, 0), state = CountState.HELD, clock = clock)
        assertEquals("nothing counted: still pending", GateVerdict.Pending, g.verdict())
        assertEquals(0L, g.countedMs())
        clock.t = TakeoverThresholds.GATE_CAP_MS
        g.feed(stereo(100, 0, 0), state = CountState.HELD, clock = clock)
        assertEquals(GateVerdict.Fail(GateFail.SIDES_TIMEOUT_HELD), g.verdict())
    }

    @Test(timeout = 30_000)
    fun `a gate that only ever saw mute times out as muted, and one that saw zeros as zero`() {
        val c1 = Clock(); val m = gate(CaptureShape.MIXED, clock = c1)
        m.feed(stereo(1_000, 0, 0), state = CountState.MUTED, clock = c1); c1.t = TakeoverThresholds.GATE_CAP_MS; m.feed(stereo(100, 0, 0), state = CountState.MUTED, clock = c1)
        assertEquals(GateVerdict.Fail(GateFail.SIDES_TIMEOUT_MUTED), m.verdict())
        val c2 = Clock(); val z = gate(CaptureShape.MIXED, clock = c2)
        z.feed(stereo(1_000, 0, 0), state = CountState.UNREADABLE, clock = c2); c2.t = TakeoverThresholds.GATE_CAP_MS; z.feed(stereo(100, 0, 0), state = CountState.UNREADABLE, clock = c2)
        assertEquals(GateVerdict.Fail(GateFail.SIDES_TIMEOUT_ZERO), z.verdict())
    }

    @Test(timeout = 30_000)
    fun `a re-arm judges the new capture from the start and keeps the reference`() {
        val g = gate(CaptureShape.MIXED); g.feed(stereo(2_500, 5_000, 5_000, identical = true)); assertTrue(g.verdict() is GateVerdict.Pass)
        g.rearm(); assertEquals(GateVerdict.Pending, g.verdict())
        g.feed(stereo(2_500, 5_000, 0)); assertEquals(GateVerdict.Fail(GateFail.SIDES_ZERO, 1), g.verdict())
    }

    @Test(timeout = 30_000)
    fun `after PASS a mid-call zero span is reported once and never ends the stream (R5-M4)`() {
        val zeros = ArrayList<Pair<Int, Long>>()
        val g = gate(CaptureShape.MIXED, zeros = zeros); g.feed(stereo(2_500, 5_000, 5_000, identical = true))
        assertTrue(g.verdict() is GateVerdict.Pass)
        g.feed(stereo(5_000, 5_000, 0)) // the right side goes to exact zero for 5 s
        assertTrue("still a pass", g.verdict() is GateVerdict.Pass)
        assertEquals("reported once, for the right channel", listOf(1 to TakeoverThresholds.GATE_COUNTED_MS), zeros)
    }
}
