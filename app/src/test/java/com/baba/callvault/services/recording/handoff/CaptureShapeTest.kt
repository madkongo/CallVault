package com.baba.callvault.services.recording.handoff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** G02-D2 slice (e): the shape of a capture, the reference part 2 is held to, and the stored shape. */
class CaptureShapeTest {
    private val rate = 48_000

    /** [ms] of stereo: left a 440 Hz-ish square of [l], right of [r]; identical when l == r and the same phase. */
    private fun stereo(ms: Int, l: Int, r: Int, phaseShiftRight: Int = 0): ByteArray {
        val frames = rate * ms / 1000
        val out = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val sl = if ((i / 50) % 2 == 0) l else -l
            val sr = if (((i + phaseShiftRight) / 50) % 2 == 0) r else -r
            out[4 * i] = sl.toByte(); out[4 * i + 1] = (sl shr 8).toByte(); out[4 * i + 2] = sr.toByte(); out[4 * i + 3] = (sr shr 8).toByte()
        }
        return out
    }

    private fun measure(pcm: ByteArray, channels: Int = 2, counting: Boolean = true): CaptureShape {
        val m = CaptureShapeMeter(channels, rate); m.accept(pcm, pcm.size, counting); return m.shape()
    }

    @Test
    fun `one signal on both channels, bit for bit, is MIXED`() = assertEquals(CaptureShape.MIXED, measure(stereo(4_000, 3_000, 3_000)))

    @Test
    fun `two different talkers, 60 dB apart in isolation, are SEPARATED`() {
        // L loud, R a different pattern (shifted phase and another level): the side channel carries a second voice
        assertEquals(CaptureShape.SEPARATED, measure(stereo(4_000, 8_000, 2_000, phaseShiftRight = 25)))
    }

    @Test
    fun `a copy at a different level is MIXED by the 6 dB rule even when not bit-identical`() {
        // R is L scaled down: the side channel is far below the mid, so one voice
        assertEquals(CaptureShape.MIXED, measure(stereo(4_000, 6_000, 5_000)))
    }

    @Test
    fun `a one-channel capture is MONO at once`() = assertEquals(CaptureShape.MONO, measure(ByteArray(960), channels = 1))

    @Test
    fun `too short or too quiet is UNKNOWN, never mixed and never separated`() {
        assertEquals(CaptureShape.UNKNOWN, measure(stereo(2_000, 3_000, 3_000))) // under 3 s of sound
        assertEquals(CaptureShape.UNKNOWN, measure(stereo(5_000, 50, 50)))      // dither only, no sound window counts
    }

    @Test
    fun `windows are not counted while mute or hold are not clear`() =
        assertEquals(CaptureShape.UNKNOWN, measure(stereo(5_000, 3_000, 3_000), counting = false))

    @Test
    fun `reset starts the measure over`() {
        val m = CaptureShapeMeter(2, rate)
        val p = stereo(4_000, 3_000, 3_000)
        m.accept(p, p.size, true); assertEquals(CaptureShape.MIXED, m.shape())
        m.reset(); assertEquals(CaptureShape.UNKNOWN, m.shape())
    }

    @Test
    fun `part 1's own shape is the reference first`() {
        val r = ShapeReference.choose(CaptureShape.SEPARATED, StoredShape(CaptureShape.MIXED, RouteClass.BUILTIN, "h", 1L), RouteClass.BUILTIN, "h")
        assertEquals(ShapeReference(CaptureShape.SEPARATED, ShapeSource.PART1), r)
    }

    @Test
    fun `an unknown part 1 uses the stored shape only when the route and the fingerprint match`() {
        val stored = StoredShape(CaptureShape.SEPARATED, RouteClass.BUILTIN, "hash1", 5L)
        assertEquals(ShapeReference(CaptureShape.SEPARATED, ShapeSource.STORED), ShapeReference.choose(CaptureShape.UNKNOWN, stored, RouteClass.BUILTIN, "hash1"))
        assertEquals(ShapeReference.NONE, ShapeReference.choose(CaptureShape.UNKNOWN, stored, RouteClass.BLUETOOTH, "hash1"))
        assertEquals("an OS update changes the fingerprint", ShapeReference.NONE, ShapeReference.choose(CaptureShape.UNKNOWN, stored, RouteClass.BUILTIN, "hash2"))
        assertEquals(ShapeReference.NONE, ShapeReference.choose(CaptureShape.UNKNOWN, null, RouteClass.BUILTIN, "hash1"))
    }

    @Test
    fun `the finish stores a known shape and never UNKNOWN`() {
        assertNull(StoredShape.forFinish(CaptureShape.UNKNOWN, RouteClass.BUILTIN, "h", 1L))
        val s = StoredShape.forFinish(CaptureShape.MONO, RouteClass.WIRED, "h", 9L)!!
        assertEquals(s, StoredShape.parse(s.encode()))
    }

    @Test
    fun `garbage is no stored shape`() {
        listOf(null, "", "x", "SEPARATED|BUILTIN|h", "UNKNOWN|BUILTIN|h|1", "SEPARATED|MARS|h|1", "SEPARATED|BUILTIN||1", "SEPARATED|BUILTIN|h|x")
            .forEach { assertNull("'$it'", StoredShape.parse(it)) }
    }
}
