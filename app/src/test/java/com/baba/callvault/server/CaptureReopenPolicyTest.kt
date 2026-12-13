/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #569, design §2.1 and §2.2: when a dead record may be reopened and how long to wait first. */
class CaptureReopenPolicyTest {

    private fun waits(p: CaptureReopenPolicy, n: Int): List<Long> = List(n) { p.nextWaitMs().also { p.attemptMade() } }

    @Test
    fun `after a short first segment the burst waits 400, 800, 1600, 3200, 6400 ms`() {
        val p = CaptureReopenPolicy().also { it.segmentStarted(); it.audioDelivered(10_000L); it.died() }
        assertEquals(listOf(400L, 800L, 1_600L, 3_200L, 6_400L), waits(p, 5))
    }

    @Test
    fun `after a healthy segment the first attempt waits 0`() {
        val p = CaptureReopenPolicy().also { it.segmentStarted(); it.audioDelivered(30_000L); it.died() }
        assertEquals(listOf(0L, 800L, 1_600L, 3_200L, 6_400L), waits(p, 5))
    }

    @Test
    fun `the budget returns at 30 s of healthy audio and not at 29`() {
        val spent = { dies: Long ->
            val p = CaptureReopenPolicy().also { it.segmentStarted(); it.audioDelivered(1_000L); it.died() }
            waits(p, 5)
            p.segmentStarted(); p.audioDelivered(dies); p.died()
            p
        }
        assertFalse(spent(30_000L).isProbeNext)
        assertEquals(0L, spent(30_000L).nextWaitMs())
        assertTrue("29 s is not healthy", spent(29_999L).isProbeNext)
        assertEquals(30_000L, spent(29_999L).nextWaitMs())
    }

    @Test
    fun `after the burst the probes wait 30 s, 60 s, then 120 s for ever`() {
        val p = CaptureReopenPolicy().also { it.segmentStarted(); it.audioDelivered(1_000L); it.died() }
        waits(p, 5)
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 120_000L, 120_000L), waits(p, 5))
    }

    @Test
    fun `a refused gate is not an attempt, so the schedule does not move`() {
        val p = CaptureReopenPolicy().also { it.segmentStarted(); it.audioDelivered(1_000L); it.died() }
        assertEquals(400L, p.nextWaitMs())
        assertEquals(400L, p.nextWaitMs())
    }

    @Test
    fun `flapping, each record dying within 30 s, goes on to the slow probes and stays there`() {
        val p = CaptureReopenPolicy()
        repeat(5) { p.segmentStarted(); p.audioDelivered(5_000L); p.died(); p.nextWaitMs(); p.attemptMade() }
        p.segmentStarted(); p.audioDelivered(5_000L); p.died()
        assertTrue(p.isProbeNext)
        assertEquals(30_000L, p.nextWaitMs())
    }

    // ---- the free look and the audio-based budget (design §2.5, T6, T6b, T7) ----

    @Test
    fun `the free look is spent once and comes back only after 30 s of real audio, never on one good read`() {
        val f = FreeLook()
        assertTrue(f.spend())
        assertFalse("spent", f.spend())
        f.audioDelivered(21L) // one chunk of real audio
        assertFalse("one good read does not re-arm it", f.spend())
        f.audioDelivered(CaptureReopenPolicy.REARM_AUDIO_MS - 21L - 1L)
        assertFalse("29.999 s is not enough", f.spend())
        f.audioDelivered(1L)
        assertTrue("30 s of audio re-arms it", f.spend())
        assertFalse(f.spend())
    }

    @Test
    fun `audio delivered before the free look was spent does not count toward its re-arm`() {
        val f = FreeLook()
        f.audioDelivered(120_000L)
        assertTrue(f.spend())
        f.audioDelivered(29_999L)
        assertFalse(f.spend())
    }

    @Test
    fun `T6b (policy only) a record that opens and reads zeros for ever proves nothing, so the budget never returns and opens stay at about 36 an hour`() {
        val p = CaptureReopenPolicy()
        val f = FreeLook()
        p.segmentStarted()
        var opens = 0
        var t = 0L
        val hourMs = 3_600_000L
        // One chunk of real audio, then zeros: the segment delivered 21 ms, never 30 s.
        p.audioDelivered(21L)
        while (t < hourMs) {
            val free = f.spend()
            p.died()
            t += if (free) 0L else p.nextWaitMs()
            if (!free) p.attemptMade()
            if (t >= hourMs) break
            opens++
            t += CaptureReopenPolicy.ZERO_RUN_SUSPECT_MS // the reopened record reads zeros until the next suspect run
            p.segmentStarted() // a record was installed; it delivers no audio
        }
        assertTrue("opens in an hour: $opens", opens in 34..40)
    }

    @Test
    fun `a segment that delivered 30 s of real audio gives the budget back and one that delivered 29 s does not, whatever the wall clock says`() {
        val spent = CaptureReopenPolicy().also { it.segmentStarted(); it.audioDelivered(1_000L); it.died(); waits(it, 5); it.segmentStarted(); it.audioDelivered(29_000L); it.died() }
        assertTrue(spent.isProbeNext)
        val back = CaptureReopenPolicy().also { it.segmentStarted(); it.audioDelivered(1_000L); it.died(); waits(it, 5); it.segmentStarted(); it.audioDelivered(30_000L); it.died() }
        assertFalse(back.isProbeNext)
        assertEquals(0L, back.nextWaitMs())
    }

    // ---- the dead span ----

    @Test
    fun `a dead span is handed out in pieces of at most one second, and the total is exact`() {
        val s = DeadSpan(1_000L)
        assertEquals(listOf(48_000L, 48_000L, 24_000L), s.take(3_500L))
        assertEquals(emptyList<Long>(), s.take(3_500L))
        assertEquals(listOf(4_800L), s.take(3_600L))
        assertEquals(2_600L * 48L, s.framesGiven)
    }

    @Test
    fun `a span that built up while the mode was unreadable goes in as small entries, never one block`() {
        val s = DeadSpan(0L)
        val pieces = s.take(10_000L)
        assertEquals(10, pieces.size)
        assertTrue(pieces.all { it <= 48_000L })
    }

    @Test
    fun `a pad larger than the first ticks is carried into the following takes and the total stays exact`() {
        val s = DeadSpan(0L)
        s.owePad(100_000L)
        val pieces = s.take(3_000L)
        assertEquals("the pad swallows the first two seconds and part of the third", listOf(44_000L), pieces)
        assertEquals(0L, s.padStillOwed)
        assertEquals(3_000L * 48L - 100_000L, s.framesGiven)
        assertEquals(3_000L * 48L, s.framesGiven + 100_000L)
    }

    @Test
    fun `a pad smaller than one tick is taken off that tick`() {
        val s = DeadSpan(0L)
        s.owePad(1_000L)
        assertEquals(listOf(47_000L), s.take(1_000L))
    }
}
