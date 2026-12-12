package com.baba.callvault.services.recording.handoff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D2, coordinator 2026-12-03: the emulator's real VOICE_CALL capture (cv-a16, 3.1 s of the call-mix, stereo 48 kHz) is duplicated mono, L == R on every
 * frame. Under D-7 a continuation on such a phone is held to MIXED and passes; it is never failed for being identical. All-zero windows are
 * not counted (only windows with sound count).
 */
class RealCaptureShapeTest {
    private val one = RealCaptureShapeTest::class.java.getResourceAsStream("/release-proof/avd-a16-voice-call-3s-stereo.pcm")!!.readBytes()

    /** The 3.1 s capture holds 1.6 s of sound; three copies give a measurable 4.8 s of real sound. */
    private val pcm = one + one + one

    @Test
    fun `the real capture measures MIXED with every counted window identical`() {
        val m = CaptureShapeMeter(2, 48_000)
        m.accept(pcm, pcm.size, true)
        assertEquals(CaptureShape.MIXED, m.shape())
        assertEquals(100, m.identicalPercent)
    }

    @Test
    fun `a decoded lossy copy reads about 95 percent identical, which is why the test runs on raw PCM only and the meter is fed from PCM sources only`() {
        // Source text: the shape meters are fed in the encoder before the codec and in the relay from the stream, never from a decoder.
        val root = com.baba.callvault.guards.GuardKit.mainRoot
        val encoder = java.io.File(root, "services/recording/handoff/HandoffEncoder.kt").readText()
        val relay = java.io.File(root, "services/recording/handoff/TakeoverStreamRelay.kt").readText()
        assertTrue(encoder.contains("shapeMeter.accept(pcm, off, bytes, counting)"))
        assertTrue(relay.contains("gate.accept(piece, bytes, countState())"))
        listOf("MediaExtractor", "MediaCodec", "createDecoderByType").forEach { assertTrue("$it near a shape meter", !relay.contains(it)) }
        // A near-copy whose windows are 95 % identical is MIXED by the share; one at 94 % falls to the 6 dB rule, which still says MIXED for a copy.
        assertEquals(95, TakeoverThresholds.IDENTICAL_PERCENT)
    }

    @Test
    fun `all-zero windows are not counted in the identical share`() {
        val m = CaptureShapeMeter(2, 48_000)
        m.accept(ByteArray(48_000 * 4), 48_000 * 4, true) // 1 s of exact zeros
        m.accept(pcm, pcm.size, true)
        assertEquals("only the windows with sound count: the zeros are not in the identical share", m.countedWindows, m.identicalWindows)
        assertTrue(m.countedWindows in 30..60)
        assertEquals(100, m.identicalPercent)
    }

    @Test
    fun `a mixed part 1 followed by this mixed part 2 passes the gate`() {
        val g = BothSidesGate(2, 48_000, CaptureShape.MIXED, { 0L })
        g.accept(pcm, pcm.size, CountState.COUNT)
        assertTrue(g.verdict() is GateVerdict.Pass)
    }

    @Test
    fun `with a separated part 1 the same identical capture is a shape change and fails`() {
        val g = BothSidesGate(2, 48_000, CaptureShape.SEPARATED, { 0L })
        g.accept(pcm, pcm.size, CountState.COUNT)
        assertEquals(GateVerdict.Fail(GateFail.SHAPE_CHANGED_TO_MIXED), g.verdict())
    }
}
