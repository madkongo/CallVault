package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.server.CaptureLevelMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 slice (d), design §3.8: a takeover's gap is a class of its own in the level record, and no verdict rule reads it as silence or sound. */
class GapWindowsTest {
    private val loud = 3_000

    private fun builder(channels: Int = 2) = CaptureLevelTrack.Builder(channels)
    @Test
    fun `a gap window is its own run, never merged with zeros or sound, and it round-trips as G`() {
        val b = builder(); b.windows(10, loud); repeat(5) { b.addGap() }; b.windows(10, 0)
        val t = b.build()
        assertEquals(25, t.windows)
        assertEquals(LevelClass.GAP, t.classAt(0, 12))
        assertEquals(LevelClass.ZERO, t.classAt(0, 20))
        assertEquals(5, t.gapWindows(0, 25))
        val parsed = CaptureLevelTrack.parse(t.line())!!
        assertEquals(LevelClass.GAP, parsed.classAt(1, 10)); assertEquals(5, parsed.gapWindows(0, 25))
        assertTrue(t.line().contains("G5"))
    }

    @Test
    fun `an older line without a G still parses, and a code this build does not know is no record at all (not measured)`() {
        assertNotNull(CaptureLevelTrack.parse("levels2: ch=1 w=100 n=3 c0=S3:0-2"))
        assertNull(CaptureLevelTrack.parse("levels2: ch=1 w=100 n=3 c0=Q3"))
    }

    @Test
    fun `allAre ignores gap windows, so a side that is zero everywhere it was measured is still dead`() {
        val b = builder(); repeat(20) { b.add(intArrayOf(loud, 0)) }; repeat(10) { b.addGap() }; repeat(20) { b.add(intArrayOf(loud, 0)) }
        val t = b.build()
        assertTrue(t.allAre(1, LevelClass.ZERO, 0, t.windows))
        assertFalse("a gap is not zero, and it is not sound", t.has(1, LevelClass.SOUND, 0, t.windows))
        assertEquals(1, CallVerdict.deadChannel(t, 0, t.windows))
    }

    @Test
    fun `a gap of its own measures nothing, so allAre of a range that is only gap is false`() {
        val b = builder(); repeat(5) { b.addGap() }
        assertFalse(b.build().allAre(0, LevelClass.ZERO, 0, 5))
    }

    @Test
    fun `a gap splits a stretch of zeros and ends a trailing run (never extends one)`() {
        val b = builder(1); repeat(10) { b.add(intArrayOf(0)) }; repeat(10) { b.addGap() }; repeat(10) { b.add(intArrayOf(0)) }
        val t = b.build()
        assertEquals(listOf(0 to 10, 20 to 30), t.zeroStretches(0, 0, 30))
        assertEquals(10, t.trailingAllZeroWindows(0, 30))
        val gapAtEnd = builder(1).also { x -> repeat(10) { x.add(intArrayOf(0)) }; repeat(10) { x.addGap() } }.build()
        assertEquals("a trailing gap is not a trailing zero tail", 0, gapAtEnd.trailingAllZeroWindows(0, 20))
    }

    @Test
    fun `the meter closes a gap that fills at least half a window as a GAP window, and publishes no live zero run for it`() {
        val live = ArrayList<Long>()
        val m = CaptureLevelMeter(1, 48_000, { live += it }, null)
        val sound = ByteArray(4_800 * 2) { i -> if (i % 2 == 1) 0x0B else 0x00 } // 100 ms of loud samples
        m.accept(sound, sound.size)
        val before = live.size
        m.acceptGap(4_800 * 3) // 300 ms gap
        assertEquals("no live zero-run publish for a gap window", before, live.size)
        m.accept(sound, sound.size)
        val t = m.levels().track!!
        assertEquals(5, t.windows)
        assertEquals(3, t.gapWindows(0, 5))
        assertEquals(LevelClass.SOUND, t.classAt(0, 4))
    }

    @Test
    fun `a window with a small gap in it is judged by its audio`() {
        val m = CaptureLevelMeter(1, 48_000)
        val sound = ByteArray(4_000 * 2) { i -> if (i % 2 == 1) 0x0B else 0x00 }
        m.accept(sound, sound.size)
        m.acceptGap(800) // 800 of 4_800 frames: under half
        val t = m.levels().track!!
        assertEquals(0, t.gapWindows(0, t.windows))
        assertEquals(LevelClass.SOUND, t.classAt(0, 0))
    }

    @Test
    fun `an offset read measures from the offset`() {
        val m = CaptureLevelMeter(1, 48_000)
        val buf = ByteArray(4_800 * 2 * 2) // 200 ms: the first 100 ms zeros, the second loud
        for (i in 4_800 * 2 until buf.size step 2) buf[i + 1] = 0x0B
        m.accept(buf, 4_800 * 2, 4_800 * 2)
        val t = m.levels().track!!
        assertEquals(LevelClass.SOUND, t.classAt(0, 0))
    }

    // ---- the verdict: a gap is subtracted, never silence, never sound ----

    private fun track(channels: Int, build: CaptureLevelTrack.Builder.() -> Unit) = CaptureLevelTrack.Builder(channels).apply(build).build()

    private fun facts(t: CaptureLevelTrack) = CallFacts(
        path = CapturePath.DIRECT, finish = FinishState.FINALISED, sizeBytes = 500_000L, daemonLost = false, track = t, connection = Connection.Yes(0L),
        muteSpans = emptyList(), holdSpans = emptyList(), holdUnknownSpans = emptyList(), holdKnownNotHeldAtMs = -1L,
        zeroRunSupported = true, micBlockedAtMs = emptyList(), readFaultMs = 0L, voip = null, noSoundReason = FailureReason.NO_SOUND,
        legacyLoudest = -1, legacyMillis = 0L, nearChannel = 0, micAllowedAtMs = emptyList(), nearSource = "app",
    )

    @Test
    fun `sound, a long gap, sound again is not failed - and no longer Verified, the file has a hole (r2 H3)`() {
        val t = track(2) { windows(50, loud); repeat(300) { addGap() }; windows(50, loud) }
        assertEquals(CallOutcome.Unverified(com.baba.callvault.data.health.UnverifiedReason.GAP_RESUMED), CallVerdict.judge(facts(t)))
    }

    @Test
    fun `a gap never makes a call silent - a short part and a long gap are not judged as nothing heard`() {
        val t = track(2) { windows(20, 0); repeat(600) { addGap() } } // 2 s of zeros and 60 s of gap
        assertFalse(CallVerdict.judge(facts(t)) is CallOutcome.Failed)
    }

    @Test
    fun `a gap at the end is not a zero tail`() {
        val t = track(2) { windows(100, loud); repeat(200) { addGap() } }
        assertFalse(CallVerdict.judge(facts(t)) is CallOutcome.Failed)
    }

    @Test
    fun `a side that is zero in every measured window is still named lost, gap or not`() {
        val t = track(2) { repeat(60) { add(intArrayOf(loud, 0)) }; repeat(100) { addGap() }; repeat(60) { add(intArrayOf(loud, 0)) } }
        assertTrue(CallVerdict.judge(facts(t)) is CallOutcome.Failed)
    }

    @Test
    fun `a side with sound before the gap and zeros after is not a whole-call dead side`() {
        val t = track(2) { repeat(60) { add(intArrayOf(loud, loud)) }; repeat(100) { addGap() }; repeat(60) { add(intArrayOf(loud, 0)) } }
        val outcome = CallVerdict.judge(facts(t))
        assertFalse(outcome.toString(), outcome == CallOutcome.Failed(FailureReason.SIDE_LOST) || outcome == CallOutcome.Failed(FailureReason.OTHER_SIDE_LOST))
    }

    private fun CaptureLevelTrack.Builder.windows(n: Int, p: Int) = repeat(n) { add(intArrayOf(p, p)) }

    @Test
    fun `L3 - a lossy record subtracts its gap windows too, so a short silent part and a long gap are not judged as nothing heard`() {
        val t = track(2) { windows(20, 0); repeat(600) { addGap() } }
        val lossy = facts(t).copy(trackLossy = true)
        assertFalse(CallVerdict.judge(lossy) is CallOutcome.Failed)
    }
}
