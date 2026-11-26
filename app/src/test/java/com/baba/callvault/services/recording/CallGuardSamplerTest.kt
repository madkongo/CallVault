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

/** BabApps #432: the sampler keeps spans, not single stamps, and reads Microphone access whenever a channel goes to zeros. */
class CallGuardSamplerSpansTest {

    private var clock = 100_000L
    private var zero = 0L
    private var anyZero = 0L
    private var muted = false
    private var hold: Boolean? = false
    private var mic: Boolean? = false
    private var micReads = 0

    private fun sampler() = CallGuardSampler(
        readZeroRunMs = { zero },
        isMuted = { muted },
        readHold = { hold },
        nowMs = { clock },
        readAnyZeroRunMs = { anyZero },
        readMicBlocked = { micReads++; mic },
    )

    private fun CallGuardSampler.run(ticks: Int) = repeat(ticks) { tick(); clock += 1_000L }

    @Test
    fun `path 16, a mute is kept as a span with its start and its last seen second`() {
        val s = sampler()
        s.run(2)
        muted = true; s.run(5)
        muted = false; s.run(3)
        muted = true; s.run(2)
        assertEquals(listOf(com.baba.callvault.services.recording.verdict.Span(102_000L, 106_000L),
            com.baba.callvault.services.recording.verdict.Span(110_000L, 111_000L)), s.seen.muteSpans)
    }

    @Test
    fun `path 15, a hold read during a long zero run is a span back to where the zeros began`() {
        val s = sampler()
        zero = 8_000L; hold = true
        s.run(1) // at 100_000: the run began 8 s earlier
        zero = 12_000L
        s.run(4) // next read at 104_000 extends the same span
        assertEquals(listOf(com.baba.callvault.services.recording.verdict.Span(92_000L, 104_000L)), s.seen.holdSpans)
        assertEquals(104_000L, s.seen.mutedOrHeldAtMs)
    }

    @Test
    fun `an unreadable hold answer is an unknown span and a not-held one is stamped`() {
        val s = sampler()
        zero = 6_000L; hold = null
        s.run(1)
        assertEquals(1, s.seen.holdUnknownSpans.size)
        assertEquals(emptyList<com.baba.callvault.services.recording.verdict.Span>(), s.seen.holdSpans)
        hold = false
        s.run(4)
        assertEquals(104_000L, s.seen.holdKnownNotHeldAtMs)
    }

    @Test
    fun `path 17, Microphone access is read once when any channel has been zero for two seconds, not before`() {
        val s = sampler()
        anyZero = 1_900L
        s.run(5)
        assertEquals(0, micReads)
        anyZero = 2_000L
        s.run(5)
        assertEquals(1, micReads)
    }

    @Test
    fun `path 17, a blocked reading is kept with its time, and a later zero run reads again only after 30 s`() {
        val s = sampler()
        mic = true
        anyZero = 3_000L
        s.run(2)
        assertEquals(listOf(100_000L), s.seen.micBlockedAtMs)
        anyZero = 0L; s.run(2) // sound came back
        anyZero = 2_500L; s.run(1) // a new run 4 s after the last read: too soon
        assertEquals(1, micReads)
        clock += 30_000L
        anyZero = 0L; s.run(1)
        anyZero = 2_500L; s.run(1)
        assertEquals(2, micReads)
        assertEquals(2, s.seen.micReads)
    }

    @Test
    fun `a run that never lets sound return is read once, however long it lasts`() {
        val s = sampler()
        anyZero = 3_000L
        s.run(60)
        anyZero = 1_000L; s.run(1) // a dip that is not sound
        anyZero = 3_000L; s.run(60)
        assertEquals(1, micReads)
    }

    @Test
    fun `a failed or busy read is not counted as read and is retried at the next eligible moment, 30 s on`() {
        val s = sampler()
        mic = null
        anyZero = 3_000L
        s.run(29)
        assertEquals("one attempt in the first 30 s", 1, micReads)
        assertEquals(0, s.seen.micReads)
        mic = true
        s.run(2)
        assertEquals(2, micReads)
        assertEquals(1, s.seen.micReads)
        assertEquals(1, s.seen.micBlockedAtMs.size)
    }

    @Test
    fun `an allowed or unreadable reading is no blocked time, and a throwing read is no information`() {
        val s = CallGuardSampler({ 0L }, { false }, { false }, { clock }, readAnyZeroRunMs = { 5_000L }, readMicBlocked = { throw IllegalStateException() })
        s.run(3)
        assertEquals(emptyList<Long>(), s.seen.micBlockedAtMs)
        mic = null; anyZero = 5_000L
        val t = sampler(); t.run(3)
        assertEquals(emptyList<Long>(), t.seen.micBlockedAtMs)
    }

    @Test
    fun `a reading taken by the service at the call start or six seconds in is added with its time`() {
        val s = sampler()
        s.noteMicBlocked(100_000L)
        assertEquals(listOf(100_000L), s.seen.micBlockedAtMs)
    }
}
