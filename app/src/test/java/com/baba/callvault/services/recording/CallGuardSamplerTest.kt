package com.baba.callvault.services.recording

import com.baba.callvault.server.LiveCaptureZeroRun
import com.baba.callvault.system.health.blockedOrNull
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
    fun `path 17, a blocked reading is kept with its time, and a new zero run after sound returned is read at once`() {
        val s = sampler()
        mic = true
        anyZero = 3_000L
        s.run(2)
        assertEquals(listOf(100_000L), s.seen.micBlockedAtMs)
        assertEquals("the same run is not asked again once it read BLOCKED", 1, micReads)
        anyZero = 0L; s.run(12) // sound came back, and more than 10 s passed since the last read
        anyZero = 2_500L; s.run(1) // a NEW run: exempt from the 30 s limit
        assertEquals(2, micReads)
        assertEquals(2, s.seen.micReads)
        assertEquals(listOf(100_000L, 114_000L), s.seen.micBlockedAtMs)
    }

    @Test
    fun `a zero stretch that reads allowed is read again every 30 s, never oftener, and a blocked one is read once`() {
        val allowed = sampler()
        anyZero = 3_000L
        allowed.run(95) // ticks at 0..94 s: reads at 0, 30, 60, 90
        assertEquals(4, micReads)

        micReads = 0
        clock = 100_000L
        val blocked = sampler()
        mic = true
        blocked.run(95)
        assertEquals("a reading that said BLOCKED ends the asking for this run", 1, micReads)
    }

    @Test
    fun `a new zero run that began after the last read is read at once, though 30 s have not passed`() {
        // The reviewer's call: a far blip at 10 s costs the 30 s allowance; the mic goes off at 20 s and back at 35 s.
        val s = sampler()
        val start = clock
        var t = 0
        repeat(40) {
            val sec = t
            anyZero = when {
                sec in 8..10 -> (sec - 7) * 1_000L           // the blip: 1 s, 2 s, 3 s of far zeros
                sec in 20..34 -> (sec - 19) * 1_000L         // the toggle is off: every channel zero from 20 s
                else -> 0L
            }
            mic = sec in 20..34
            s.tick(); clock += 1_000L; t++
        }
        assertEquals("one reading at the blip, one at the new run 2 s into the toggle-off stretch", 2, micReads)
        assertEquals(listOf(start + 21_000L), s.seen.micBlockedAtMs)
    }

    @Test
    fun `twenty DTX pauses of the far side cost at most six reads, and a new run within 10 s of the last read is not exempt`() {
        val s = sampler()
        repeat(120) { sec ->
            anyZero = if (sec % 6 >= 1) ((sec % 6) * 1_000L) else 0L // a 5 s pause, then 1 s of sound, over and over
            s.tick(); clock += 1_000L
        }
        assertTrue("reads: $micReads", micReads <= CallGuardSampler.MAX_TRIGGERED_READS)
        assertEquals(6, CallGuardSampler.MAX_TRIGGERED_READS)
    }

    @Test
    fun `a new run only 8 s after the last read waits for the 30 s limit`() {
        val s = sampler()
        var t = 0
        repeat(30) {
            val sec = t
            anyZero = when { sec in 1..3 -> sec * 1_000L; sec in 11..14 -> (sec - 10) * 1_000L; else -> 0L }
            s.tick(); clock += 1_000L; t++
        }
        assertEquals("the run at 11-14 s began 8 s after the read at 2 s: no exemption", 1, micReads)
    }

    @Test
    fun `every successful reading is stamped, allowed ones too, so a blocked one can be ended`() {
        val s = sampler()
        anyZero = 3_000L
        mic = false
        s.run(1)
        assertEquals(listOf(100_000L), s.seen.micAllowedAtMs)
        assertEquals(100_000L, s.seen.lastMicReadAtMs)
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

    // ---- round 5 ----

    @Test
    fun `an unreadable Microphone state is no reading at all, so a real BLOCKED reading keeps its reach`() {
        var any = 3_000L
        val s = CallGuardSampler(
            readZeroRunMs = { 0L }, isMuted = { false }, readHold = { false }, nowMs = { clock },
            readAnyZeroRunMs = { any },
            readMicBlocked = { if (clock < 105_000L) com.baba.callvault.system.health.MicPrivacy.State.BLOCKED.blockedOrNull() else com.baba.callvault.system.health.MicPrivacy.State.UNKNOWN.blockedOrNull() },
        )
        repeat(3) { s.tick(); clock += 1_000L }   // the first read says BLOCKED
        any = 0L
        repeat(14) { s.tick(); clock += 1_000L }  // sound returns, more than 10 s pass
        any = 3_000L
        repeat(3) { s.tick(); clock += 1_000L }   // a new run: its read comes back UNREADABLE
        assertEquals(listOf(100_000L), s.seen.micBlockedAtMs)
        assertEquals("an unreadable dump is not stamped as allowed", emptyList<Long>(), s.seen.micAllowedAtMs)
        assertEquals(1, s.seen.micReads)
    }

    @Test
    fun `the state-to-reading mapping, blocked is true, allowed is false, anything unreadable is null`() {
        val m = com.baba.callvault.system.health.MicPrivacy.State.values().associateWith { it.blockedOrNull() }
        assertEquals(true, m[com.baba.callvault.system.health.MicPrivacy.State.BLOCKED])
        assertEquals(false, m[com.baba.callvault.system.health.MicPrivacy.State.ALLOWED])
        assertEquals(null, m[com.baba.callvault.system.health.MicPrivacy.State.UNKNOWN])
        assertEquals(null, (null as com.baba.callvault.system.health.MicPrivacy.State?).blockedOrNull())
    }

    @Test
    fun `failed or busy reads do not spend the cap of six good reads, and after their own cap slow to a long back-off instead of stopping`() {
        val s = sampler()
        mic = null
        anyZero = 3_000L
        repeat(400) { s.tick(); clock += 1_000L } // 400 s: six failures 30 s apart, then the 5-minute back-off
        assertEquals("the failures slow down at their own cap", CallGuardSampler.MAX_FAILED_READS, micReads)
        assertTrue("and it says so", s.seen.micReadsGaveUp)
        mic = false
        var guard = 0
        while (micReads == CallGuardSampler.MAX_FAILED_READS && guard++ < 600) { s.tick(); clock += 1_000L }
        assertEquals("the first read after the back-off is taken, so a recovered shell is heard", CallGuardSampler.MAX_FAILED_READS + 1, micReads)
        assertEquals("and it counts as a good read, one of the six", 1, s.seen.micReads)
        repeat(29) { s.tick(); clock += 1_000L }
        assertEquals("inside the 30 s limit: no read yet", CallGuardSampler.MAX_FAILED_READS + 1, micReads)
        repeat(5) { s.tick(); clock += 1_000L }
        assertEquals("the good read lifted the back-off: the next read is 30 s on, not 5 min", CallGuardSampler.MAX_FAILED_READS + 2, micReads)
    }

    @Test
    fun `a good read before the failures still counts and the failures do not touch the six`() {
        val s = sampler()
        mic = false
        anyZero = 3_000L
        s.run(1)
        mic = null
        repeat(100) { s.tick(); clock += 1_000L }
        assertEquals(1, s.seen.micReads)
    }
}
