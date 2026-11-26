/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureLevelTrackTest {

    private fun build(channels: Int, windows: List<IntArray>): CaptureLevelTrack =
        CaptureLevelTrack.Builder(channels).also { b -> windows.forEach(b::add) }.build()

    @Test
    fun `zero runs are exact, and a non-zero run is sound when any window in it was sound, else dither`() {
        val t = build(2, listOf(intArrayOf(0, 0), intArrayOf(1, 5_000), intArrayOf(100, 1)))
        assertEquals(LevelClass.ZERO, t.classAt(0, 0))
        assertEquals(LevelClass.ZERO, t.classAt(1, 0))
        assertEquals(LevelClass.DITHER, t.classAt(0, 1))
        assertEquals(LevelClass.DITHER, t.classAt(0, 2))
        assertEquals(LevelClass.SOUND, t.classAt(1, 1))
        assertEquals(LevelClass.SOUND, t.classAt(1, 2))
        assertNull(t.classAt(0, 3))
        assertEquals(1, t.runsIn(0, 1, 3).size)
    }

    @Test
    fun `speech does not churn the record, a sound-dither-sound alternation is one run`() {
        val t = build(1, List(1_000) { intArrayOf(if (it % 2 == 0) 3_000 else 40) })
        assertEquals("levels2: ch=1 w=100 n=1000 c0=S1000:0-998", t.line())
    }

    @Test
    fun `the encoded size of a simulated 2 h speech call is far under the cap`() {
        val rnd = java.util.Random(432)
        val windows = 2 * 3_600 * 10
        val b = CaptureLevelTrack.Builder(2)
        // Each channel: talk bursts of 0.5-6 s separated by exact-zero pauses of 0.3-3 s, speech peaks churning above and below dither.
        val talkLeft = IntArray(2); val zeroLeft = IntArray(2)
        repeat(windows) {
            val peaks = IntArray(2)
            for (c in 0..1) {
                if (talkLeft[c] == 0 && zeroLeft[c] == 0) { talkLeft[c] = 5 + rnd.nextInt(55); zeroLeft[c] = 3 + rnd.nextInt(27) }
                if (talkLeft[c] > 0) { talkLeft[c]--; peaks[c] = if (rnd.nextInt(3) == 0) 20 else 2_000 } else { zeroLeft[c]--; peaks[c] = 0 }
            }
            b.add(peaks)
        }
        val track = b.build()
        val size = track.line().length
        println("SIM_2H_SPEECH_ENCODED_CHARS=$size runs-truncated=${track.truncated}")
        assertFalse(track.truncated)
        assertTrue("2 h speech call encoded to $size chars", size < 48 * 1024)
    }

    @Test
    fun `the builder stops adding runs once the cap is exceeded and says the record is cut`() {
        val b = CaptureLevelTrack.Builder(2)
        repeat(200_000) { b.add(if (it % 2 == 0) intArrayOf(0, 2_000) else intArrayOf(2_000, 0)) }
        val t = b.build()
        assertTrue(t.truncated)
        assertTrue("windows ${t.windows}", t.windows < 200_000)
        assertTrue(t.line().length <= CaptureLevelTrack.MAX_LINE_CHARS)
    }

    @Test
    fun `capping a huge record is quick and fits, with no test hook in production code`() {
        val windows = List(6_000) { intArrayOf(if (it % 2 == 0) 0 else 2_000, if (it % 2 == 0) 2_000 else 0) }
        val t = build(2, windows)
        val t0 = System.nanoTime()
        val cut = t.cappedTo(10_000)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 1_000)
        assertTrue(cut.truncated && cut.line().length <= 10_000)
        assertFalse(java.io.File("src/main/java/com/baba/callvault/services/recording/verdict/CaptureLevelTrack.kt").takeIf { it.isFile }
            ?.readText().orEmpty().contains("ForTest"))
    }

    @Test
    fun `the record survives the line it crosses the binder in, run for run`() {
        val windows = List(40) { intArrayOf(if (it < 10) 0 else 2_000, if (it in 5..25) 50 else 0) }
        val t = build(2, windows)
        val back = CaptureLevelTrack.parse("capture levels: ch=2 ms=4000 p0=1 p1=1\n" + t.line() + "\nother")
        assertNotNull(back)
        assertEquals(t.windows, back!!.windows)
        assertEquals(t.millis, back.millis)
        assertFalse(back.truncated)
        for (c in 0..1) for (i in 0 until t.windows) assertEquals("c$c w$i", t.classAt(c, i), back.classAt(c, i))
    }

    @Test
    fun `a long call is a few runs, not a window per character`() {
        val t = build(2, List(36_000) { intArrayOf(2_000, 2_000) })
        assertTrue(t.line().length < 100)
    }

    @Test
    fun `a line past the cap is cut at a window boundary and says so`() {
        // Alternating classes make the worst case: a run per window.
        val windows = List(4_000) { intArrayOf(if (it % 2 == 0) 0 else 2_000, if (it % 2 == 0) 2_000 else 0) }
        val t = build(2, windows)
        assertTrue(t.line().length > 10_000)
        val cut = t.cappedTo(10_000)
        assertTrue(cut.truncated)
        assertTrue(cut.windows in 1 until 4_000)
        assertTrue(cut.line().length <= 10_000)
        assertTrue(cut.line().endsWith("trunc=1"))
        val parsed = CaptureLevelTrack.parse(cut.line())
        assertTrue(parsed!!.truncated)
        assertEquals(cut.windows, parsed.windows)
    }

    @Test
    fun `a small track is not capped`() {
        val t = build(1, List(100) { intArrayOf(0) })
        assertEquals(t, t.cappedTo(CaptureLevelTrack.MAX_LINE_CHARS))
        assertFalse(t.cappedTo(CaptureLevelTrack.MAX_LINE_CHARS).truncated)
    }

    @Test
    fun `garbled, missing or inconsistent lines read as no track`() {
        assertNull(CaptureLevelTrack.parse(null))
        assertNull(CaptureLevelTrack.parse("capture levels: ch=2 ms=1000 p0=1 p1=1"))
        assertNull(CaptureLevelTrack.parse("levels2: ch=2 w=100 n=3 c0=Z3"))
        assertNull(CaptureLevelTrack.parse("levels2: ch=2 w=100 n=3 c0=Z3 c1=Q3"))
        assertNull(CaptureLevelTrack.parse("levels2: ch=2 w=100 n=3 c0=Z3 c1=S2"))
        assertNull(CaptureLevelTrack.parse("levels2: ch=3 w=100 n=1 c0=Z1 c1=Z1 c2=Z1"))
        assertNull(CaptureLevelTrack.parse("levels2: ch=1 w=250 n=1 c0=Z1"))
    }

    @Test
    fun `zero stretches are per channel and merge across runs`() {
        val t = build(2, List(10) { i -> intArrayOf(if (i in 2..6) 0 else 500, 500) })
        assertEquals(listOf(2 to 7), t.zeroStretches(0, 0, 10))
        assertEquals(emptyList<Pair<Int, Int>>(), t.zeroStretches(1, 0, 10))
        assertEquals(listOf(4 to 7), t.zeroStretches(0, 4, 10))
    }

    @Test
    fun `the trailing all-channel zero run counts only windows where every channel is zero`() {
        val t = build(2, List(10) { i -> intArrayOf(if (i >= 4) 0 else 500, if (i >= 7) 0 else 500) })
        assertEquals(3, t.trailingAllZeroWindows(0, 10))
    }

    @Test
    fun `strip removes the line and keeps the rest`() {
        val t = build(1, List(3) { intArrayOf(0) })
        assertEquals("a\nb", CaptureLevelTrack.strip("a\n${t.line()}\nb"))
    }

    @Test
    fun `a non-zero run remembers where its first sound was, one int, and clipping honours it`() {
        // ch1: ringback sound for the first 10 windows, then dither for 20 more: ONE non-zero run whose first sound is window 0.
        val t = build(2, List(30) { intArrayOf(0, if (it < 10) 3_000 else 40) })
        assertTrue(t.has(1, LevelClass.SOUND, 0, 30))
        assertTrue(t.has(1, LevelClass.SOUND, 0, 10))
        assertFalse("clipped after the first sound: the rest is dither", t.has(1, LevelClass.SOUND, 10, 30))
        assertEquals(listOf(CaptureLevelTrack.Run(LevelClass.DITHER, 20)), t.runsIn(1, 10, 30).map { CaptureLevelTrack.Run(it.level, it.count) })
    }

    @Test
    fun `sound that begins after the clip point still counts`() {
        val t = build(1, List(30) { intArrayOf(if (it < 10) 40 else 3_000) })
        assertTrue(t.has(0, LevelClass.SOUND, 10, 30))
        assertTrue(t.has(0, LevelClass.SOUND, 5, 30))
        assertFalse(t.has(0, LevelClass.SOUND, 0, 10))
    }

    @Test
    fun `the first-sound index survives the line and a cut`() {
        val t = build(1, List(30) { intArrayOf(if (it < 10) 40 else 3_000) })
        assertEquals("levels2: ch=1 w=100 n=30 c0=S30:10-29", t.line())
        val back = CaptureLevelTrack.parse(t.line())!!
        assertFalse(back.has(0, LevelClass.SOUND, 0, 10))
        assertTrue(back.has(0, LevelClass.SOUND, 10, 30))
    }

    @Test
    fun `the trailing any-channel zero is the longest trailing zero run of any one channel`() {
        val t = build(2, List(40) { intArrayOf(if (it >= 30) 0 else 2_000, 2_000) })
        assertEquals(10, t.trailingAnyZeroWindows())
    }

    // ---- round 4: a run keeps the first AND last sound window, so clipping cannot lose sound that lies after the clip point ----

    @Test
    fun `a sound run that straddles the clip point is still sound after the clip`() {
        val t = build(1, List(300) { intArrayOf(3_000) })
        assertTrue(t.has(0, LevelClass.SOUND, 100, 300))
    }

    @Test
    fun `ringback straight into speech with no zero window keeps the speech after the clip`() {
        // sound 0-9 (ringback), dither 10-14 (the answer gap), sound 15-29 (speech): one non-zero run, first 0, last 29
        val t = build(1, List(30) { intArrayOf(if (it < 10 || it >= 15) 3_000 else 40) })
        assertTrue(t.has(0, LevelClass.SOUND, 10, 30))
    }

    @Test
    fun `sound only before the clip point is still dither after it`() {
        val t = build(1, List(30) { intArrayOf(if (it < 10) 3_000 else 40) })
        assertFalse(t.has(0, LevelClass.SOUND, 10, 30))
        assertTrue(t.has(0, LevelClass.SOUND, 0, 30))
    }

    @Test
    fun `the last-sound index survives the line, a clip and a cut, and an older line without it errs toward sound`() {
        val t = build(1, List(30) { intArrayOf(if (it in 10..20) 3_000 else 40) })
        assertEquals("levels2: ch=1 w=100 n=30 c0=S30:10-20", t.line())
        val back = CaptureLevelTrack.parse(t.line())!!
        assertTrue(back.has(0, LevelClass.SOUND, 20, 30))
        assertFalse(back.has(0, LevelClass.SOUND, 21, 30))
        assertTrue(CaptureLevelTrack.parse("levels2: ch=1 w=100 n=30 c0=S30:10")!!.has(0, LevelClass.SOUND, 25, 30))
    }

    @Test
    fun `clipping is from a point to the end, and a double clip is generous, never a false silence`() {
        // Sound at both ends of one run with nothing between: clipped from both sides the middle is not known, so it reads as heard.
        val t = build(1, List(30) { intArrayOf(if (it < 5 || it >= 25) 3_000 else 40) })
        assertTrue(t.has(0, LevelClass.SOUND, 10, 20))
        assertTrue(java.io.File("src/main/java/com/baba/callvault/services/recording/verdict/CaptureLevelTrack.kt").takeIf { it.isFile }
            ?.readText().orEmpty().contains("never re-clip"))
    }
}
