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
    fun `each window is classed per channel as zero, dither or sound`() {
        val t = build(2, listOf(intArrayOf(0, 0), intArrayOf(1, 100), intArrayOf(101, 32_767)))
        assertEquals(LevelClass.ZERO, t.classAt(0, 0))
        assertEquals(LevelClass.ZERO, t.classAt(1, 0))
        assertEquals(LevelClass.DITHER, t.classAt(0, 1))
        assertEquals(LevelClass.DITHER, t.classAt(1, 1))
        assertEquals(LevelClass.SOUND, t.classAt(0, 2))
        assertEquals(LevelClass.SOUND, t.classAt(1, 2))
        assertNull(t.classAt(0, 3))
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
    fun `a line past the 64 KB cap is cut at a window boundary and says so`() {
        // Alternating classes make the worst case: a run per window.
        val windows = List(30_000) { intArrayOf(if (it % 2 == 0) 0 else 2_000, if (it % 2 == 0) 2_000 else 0) }
        val t = build(2, windows)
        assertTrue(t.line().length > CaptureLevelTrack.MAX_LINE_CHARS)
        val cut = t.cappedTo(CaptureLevelTrack.MAX_LINE_CHARS)
        assertTrue(cut.truncated)
        assertTrue(cut.windows in 1 until 30_000)
        assertTrue(cut.line().length <= CaptureLevelTrack.MAX_LINE_CHARS)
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
}
