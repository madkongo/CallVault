package com.baba.callvault.services.recording

import com.baba.callvault.server.LiveCaptureZeroRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #416 round 3: the hold probe (a dumpsys fork) must not run on a normal call. */
class CallGuardSamplerTest {

    private var clock = 10_000L
    private var zero = 0L
    private var muted = false
    private var holdAnswer: Boolean? = false

    private fun sampler() = CallGuardSampler(
        readZeroRunMs = { zero },
        isMuted = { muted },
        readHold = { holdAnswer },
        nowMs = { clock },
    )

    private fun CallGuardSampler.run(ticks: Int) = repeat(ticks) { tick(); clock += 1_000L }

    @Test
    fun `a normal call makes no hold read at all`() {
        val s = sampler()
        zero = 0L
        s.run(600)
        assertEquals(0, s.holdReads)
    }

    @Test
    fun `a zero run under five seconds makes no hold read`() {
        val s = sampler()
        zero = 4_900L
        s.run(60)
        assertEquals(0, s.holdReads)
    }

    @Test
    fun `during a long zero run the hold is read at once and then every four seconds`() {
        val s = sampler()
        zero = 6_000L
        s.run(9) // ticks 0..8: reads at 0, 4, 8
        assertEquals(3, s.holdReads)
        assertTrue(s.seen.holdKnownNotHeldAtMs >= 0)
    }

    @Test
    fun `reads stop when sound returns and a new run probes at once`() {
        val s = sampler()
        zero = 6_000L; s.run(5)
        val after = s.holdReads
        zero = 0L; s.run(20)
        assertEquals(after, s.holdReads)
        zero = 5_000L; s.run(1)
        assertEquals(after + 1, s.holdReads)
    }

    @Test
    fun `a hold answer or a mute is remembered with its time, an unreadable answer is unknown not clear`() {
        val s = sampler()
        zero = 6_000L
        holdAnswer = true; s.run(1)
        assertEquals(10_000L, s.seen.mutedOrHeldAtMs)
        holdAnswer = null; s.run(4)
        assertTrue(s.seen.holdUnknownAtMs >= 0)
        muted = true; zero = 0L; s.run(1)
        assertEquals(15_000L, s.seen.mutedOrHeldAtMs)
    }

    @Test
    fun `an old recorder without the getter is never probed and is marked unsupported`() {
        val s = sampler()
        zero = LiveCaptureZeroRun.UNSUPPORTED
        s.run(30)
        assertEquals(0, s.holdReads)
        assertTrue(s.seen.zeroRunUnsupported)
        assertFalse(s.seen.holdKnownNotHeldAtMs >= 0)
    }

    @Test
    fun `a throwing source is read as no information, never as a hold`() {
        val s = CallGuardSampler({ throw IllegalStateException() }, { throw IllegalStateException() }, { true }, { clock })
        s.run(5)
        assertEquals(0, s.holdReads)
        assertEquals(-1L, s.seen.mutedOrHeldAtMs)
    }
}
