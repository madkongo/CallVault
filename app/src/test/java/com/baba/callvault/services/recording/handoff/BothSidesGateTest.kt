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

    private fun gate(ref: CaptureShape, channels: Int = 2, clock: Clock = Clock(), zeros: MutableList<Pair<Int, Long>> = ArrayList(), reroute: () -> CaptureShape? = { null }) =
        BothSidesGate(channels, rate, ref, { clock.t }, { c, ms -> zeros += c to ms }, reroute)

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
    fun `muted and held windows are not counted, so a call on hold does not pass on nothing - and never fails on the wall clock either (r4b)`() {
        val clock = Clock(); val g = gate(CaptureShape.MIXED, clock = clock)
        g.feed(stereo(5_000, 0, 0), state = CountState.HELD, clock = clock)
        assertEquals("nothing counted: still pending", GateVerdict.Pending, g.verdict())
        assertEquals(0L, g.countedMs())
        repeat(40) { g.feed(stereo(1_000, 0, 0), state = CountState.HELD, clock = clock) } // 45 s of hold in all, past the 20 s cap
        assertEquals("hold never ends the takeover", GateVerdict.Pending, g.verdict())
        assertTrue(g.waitingOnMuteOrHold())
        g.feed(stereo(3_000, 5_000, 5_000), clock = clock)
        assertEquals("sound after the hold passes, and the wall time spent held does not count against it", GateVerdict.Pass(shapeProven = true), g.verdict())
    }

    @Test(timeout = 30_000)
    fun `r4b - a mute never fails the first check, and a side at zero while NOT muted still fails at the cap`() {
        val c1 = Clock(); val m = gate(CaptureShape.MIXED, clock = c1)
        repeat(45) { m.feed(stereo(1_000, 0, 0), state = CountState.MUTED, clock = c1) }
        assertEquals(GateVerdict.Pending, m.verdict())
        val c2 = Clock(); val z = gate(CaptureShape.MIXED, clock = c2)
        z.feed(stereo(1_000, 0, 0), state = CountState.UNREADABLE, clock = c2); c2.t = TakeoverThresholds.GATE_CAP_MS; z.feed(stereo(100, 0, 0), state = CountState.UNREADABLE, clock = c2)
        assertEquals(GateVerdict.Fail(GateFail.SIDES_TIMEOUT_ZERO), z.verdict())
    }

    @Test(timeout = 30_000)
    fun `a re-arm judges the new capture from the start and keeps the reference`() {
        val g = gate(CaptureShape.MIXED); g.feed(stereo(2_500, 5_000, 5_000, identical = true)); assertTrue(g.verdict() is GateVerdict.Pass)
        g.rearm(); assertEquals(GateVerdict.Pending, g.verdict())
        g.feed(stereo(2_500, 5_000, 0)); assertEquals("a side at exact zero is not yet a failure after a re-arm (r3: no stricter than part 1)", GateVerdict.Pending, g.verdict())
        g.feed(stereo(1_000, 5_000, 4_000)); assertTrue("the quiet side showed sound: pass", g.verdict() is GateVerdict.Pass)
    }

    @Test(timeout = 30_000)
    fun `r3 HIGH - after a re-arm 2_5 s of exact zero on one side and then sound is a good call, not an end`() {
        for (ref in listOf(CaptureShape.MIXED, CaptureShape.SEPARATED)) {
            val g = gate(ref); g.feed(stereo(4_000, 8_000, 2_000)); assertTrue(ref.name, g.verdict() is GateVerdict.Pass)
            g.rearm()
            g.feed(stereo(2_500, 8_000, 0)) // the HAL is reconfiguring: one side is digital zero for a moment
            assertEquals(ref.name, GateVerdict.Pending, g.verdict())
            g.feed(stereo(4_000, 8_000, 2_000))
            assertTrue("$ref: ${g.verdict()}", g.verdict() is GateVerdict.Pass)
        }
    }

    @Test(timeout = 30_000)
    fun `r3 HIGH - after a re-arm a side that stays exact zero fails only at the counted cap, the same as the first check`() {
        val g = gate(CaptureShape.MIXED); g.feed(stereo(2_500, 5_000, 5_000, identical = true)); assertTrue(g.verdict() is GateVerdict.Pass)
        g.rearm()
        g.feed(stereo(19_000, 5_000, 0)); assertEquals("19 s counted: still waiting", GateVerdict.Pending, g.verdict())
        g.feed(stereo(1_100, 5_000, 0)); assertEquals(GateVerdict.Fail(GateFail.SIDES_ZERO, 1), g.verdict())
    }

    @Test(timeout = 30_000)
    fun `r3 HIGH - after a re-arm muted or held time never counts toward the cap and never fails by the wall clock`() {
        for (state in listOf(CountState.MUTED, CountState.HELD, CountState.UNREADABLE)) {
            val clock = Clock(); val g = gate(CaptureShape.MIXED, clock = clock)
            g.feed(stereo(2_500, 5_000, 5_000, identical = true), clock = clock); assertTrue(g.verdict() is GateVerdict.Pass)
            g.rearm()
            g.feed(stereo(30_000, 0, 0), state = state, clock = clock)
            clock.t += TakeoverThresholds.GATE_CAP_MS * 3
            g.feed(stereo(100, 0, 0), state = state, clock = clock)
            assertEquals(state.name, GateVerdict.Pending, g.verdict())
        }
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

    @Test(timeout = 30_000)
    fun `r3 HIGH - a route change after a re-arm is judged by the new route's reference, so separated then mixed passes`() {
        var asked = 0
        val g = gate(CaptureShape.SEPARATED, reroute = { asked++; CaptureShape.UNKNOWN }) // the new route has no stored shape: the whole-call rule
        g.feed(stereo(4_000, 8_000, 2_000)); assertEquals(GateVerdict.Pass(shapeProven = true), g.verdict())
        g.rearm()
        g.feed(stereo(4_000, 5_000, 5_000, identical = true))
        assertTrue("${g.verdict()}", g.verdict() is GateVerdict.Pass)
        assertEquals("asked once, before the shape fail", 1, asked)
    }

    @Test(timeout = 30_000)
    fun `r3 HIGH - a route change to a route whose stored shape is separated holds the new capture to separated`() {
        val g = gate(CaptureShape.MIXED, reroute = { CaptureShape.SEPARATED })
        g.feed(stereo(2_500, 5_000, 5_000, identical = true)); assertTrue(g.verdict() is GateVerdict.Pass)
        g.rearm()
        // MIXED reference never fails a shape, so the route's own reference is not consulted; the level rule only.
        g.feed(stereo(4_000, 5_000, 5_000, identical = true)); assertTrue(g.verdict() is GateVerdict.Pass)
    }

    @Test(timeout = 30_000)
    fun `r3 HIGH - on the same route (the reroute answers null) a shape change from separated to mixed still fails after a re-arm`() {
        val g = gate(CaptureShape.SEPARATED)
        g.feed(stereo(4_000, 8_000, 2_000)); assertTrue(g.verdict() is GateVerdict.Pass)
        g.rearm()
        g.feed(stereo(4_000, 5_000, 5_000, identical = true))
        assertEquals(GateVerdict.Fail(GateFail.SHAPE_CHANGED_TO_MIXED), g.verdict())
    }

    @Test(timeout = 30_000)
    fun `r4 M - the FIRST check takes the current route's reference too - separated part 1, a route change, a good mixed part 2 passes`() {
        var asked = 0
        val g = gate(CaptureShape.SEPARATED, reroute = { asked++; CaptureShape.UNKNOWN }) // the new route has no stored shape: the whole-call rule
        g.feed(stereo(4_000, 5_000, 5_000, identical = true))
        assertEquals(GateVerdict.Pass(shapeProven = true), g.verdict())
        assertEquals(1, asked)
    }

    @Test(timeout = 30_000)
    fun `r4 M - on the same route the first check still fails a mixed part 2, after one ask`() {
        var asked = 0
        val g = gate(CaptureShape.SEPARATED, reroute = { asked++; null })
        g.feed(stereo(4_000, 5_000, 5_000, identical = true))
        assertEquals(GateVerdict.Fail(GateFail.SHAPE_CHANGED_TO_MIXED), g.verdict())
        assertEquals(1, asked)
    }

    @Test(timeout = 30_000)
    fun `a reroute that keeps answering cannot loop`() {
        var asked = 0
        val rearmed = gate(CaptureShape.SEPARATED, reroute = { asked++; CaptureShape.SEPARATED })
        rearmed.feed(stereo(4_000, 8_000, 2_000)); rearmed.rearm()
        rearmed.feed(stereo(4_000, 5_000, 5_000, identical = true))
        assertEquals("the new reference is still SEPARATED, so it fails, after one ask", GateVerdict.Fail(GateFail.SHAPE_CHANGED_TO_MIXED), rearmed.verdict())
        assertEquals(1, asked)
    }

    @Test(timeout = 30_000)
    fun `r4 Kotlin M - a pending gate that is being muted or held says so, and says no once sound counts`() {
        val g = gate(CaptureShape.MIXED); g.rearm()
        assertTrue(!g.waitingOnMuteOrHold())
        g.feed(stereo(500, 5_000, 5_000), state = CountState.MUTED)
        assertTrue(g.waitingOnMuteOrHold())
        g.feed(stereo(500, 5_000, 5_000), state = CountState.HELD)
        assertTrue(g.waitingOnMuteOrHold())
        g.feed(stereo(500, 5_000, 5_000))
        assertTrue(!g.waitingOnMuteOrHold())
    }

    @Test(timeout = 30_000)
    fun `r4c - a mute reading that is unavailable for the whole check never ends it - both sides with sound pass, and the line is said once`() {
        val clock = Clock(); var said = 0
        val g = BothSidesGate(2, rate, CaptureShape.MIXED, { clock.t }, { _, _ -> }, { null }, { said++ })
        repeat(25) { g.feed(stereo(1_000, 8_000, 2_000), state = CountState.UNREADABLE, clock = clock) } // 25 s, past the 20 s cap
        assertEquals(GateVerdict.Pass(shapeProven = true), g.verdict())
        assertEquals(1, said)
    }

    @Test(timeout = 30_000)
    fun `r4c - a mute reading that is unavailable and a side at zero stays pending, never fails and never passes, even after the cap`() {
        val clock = Clock()
        val g = gate(CaptureShape.MIXED, clock = clock)
        repeat(25) { g.feed(stereo(1_000, 8_000, 0), state = CountState.UNREADABLE, clock = clock) }
        assertEquals(GateVerdict.Pending, g.verdict())
        assertTrue(g.waitingOnMuteOrHold())
        val r = gate(CaptureShape.MIXED, clock = Clock()); r.rearm()
        repeat(25) { r.feed(stereo(1_000, 8_000, 0), state = CountState.UNREADABLE) }
        assertEquals("a re-armed gate waits as well", GateVerdict.Pending, r.verdict())
    }
}
