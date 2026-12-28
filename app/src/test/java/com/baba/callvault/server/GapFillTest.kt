/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.encoder.EncoderPump.Feed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #571: the encoder side of the fill. Silence owed (lost before the encoder, or refused by the codec) is paid in pieces before the next real chunk, and the invariant of the file's length holds. */
class GapFillTest {

    private class Fed(val ptsUs: Long, val frames: Int)

    private class Rig(bytesPerFrame: Int = 2, var answer: (Int) -> Feed = { Feed.QUEUED }, var expired: Boolean = false) {
        val fed = ArrayList<Fed>()
        val told = ArrayList<Int>()
        val fill = GapFill(
            encodeBytesPerFrame = bytesPerFrame,
            feed = { zeros, len, pts ->
                assertTrue("silence is zeros", (0 until len).all { zeros[it].toInt() == 0 })
                val r = answer(fed.size)
                fed += Fed(pts, len / bytesPerFrame)
                r
            },
            onSilence = { told += it },
            expired = { expired },
        )
    }

    @Test
    fun `owed silence is fed in pieces of at most 1024 frames at the true position`() {
        val r = Rig()
        r.fill.chunkFed(Feed.QUEUED, 1_000)
        r.fill.oweUnseen(2_500L)

        r.fill.pay()

        assertEquals(listOf(1024, 1024, 452), r.fed.map { it.frames })
        assertEquals(listOf(1_000L, 2_024L, 3_048L).map { it * 1_000_000L / 48_000L }, r.fed.map { it.ptsUs })
        assertEquals("the meter and the speakers are told only for frames nobody saw", listOf(1024, 1024, 452), r.told)
        assertEquals(3_500L, r.fill.totalFrames)
        assertEquals(0L, r.fill.owedFrames)
    }

    @Test
    fun `a chunk the codec dropped is owed back, and the meter is not told twice`() {
        val r = Rig()

        r.fill.chunkFed(Feed.DROPPED, 1_024)
        assertEquals(1_024L, r.fill.owedFrames)
        assertEquals("a dropped chunk's time is not on the file yet", 0L, r.fill.totalFrames)
        r.fill.pay()

        assertEquals(listOf(1_024), r.fed.map { it.frames })
        assertEquals("the meter and the speakers saw the real chunk already", emptyList<Int>(), r.told)
        assertEquals(1_024L, r.fill.totalFrames)
        assertEquals(1_024L, r.fill.filledDroppedFrames)
    }

    @Test
    fun refusedRemainder() {
        val r = Rig(answer = { if (it == 1) Feed.DROPPED else Feed.QUEUED })
        r.fill.oweUnseen(3_000L)

        r.fill.pay()

        assertEquals("one piece fed, one refused, then the pass ends", 2, r.fed.size)
        assertEquals(1L, r.fill.zeroPiecesDropped)
        assertEquals(3_000L - 1_024L, r.fill.splicedFrames)
        assertEquals(1_024L, r.fill.totalFrames)

        r.answer = { Feed.QUEUED }
        r.fill.pay()
        assertEquals(0L, r.fill.owedFrames)
        assertEquals(1_024L, r.fill.totalFrames)
    }

    @Test
    fun `a wedged codec stops the filling and everything still owed is counted as spliced`() {
        val r = Rig(answer = { if (it == 0) Feed.QUEUED else Feed.WEDGED })
        r.fill.oweUnseen(5_000L)

        r.fill.pay()
        r.fill.chunkFed(Feed.WEDGED, 1_024)
        r.fill.pay()

        assertEquals(2, r.fed.size)
        assertEquals(0L, r.fill.owedFrames)
        assertEquals(5_000L - 1_024L + 1_024L, r.fill.splicedFrames)
        assertTrue(r.fill.wedged)
    }

    @Test
    fun `after the stop budget what is still owed is spliced, not fed`() {
        val r = Rig()
        r.fill.oweUnseen(10_000L)
        r.expired = true

        r.fill.pay()

        assertEquals(0, r.fed.size)
        assertEquals(10_000L, r.fill.splicedFrames)
        assertEquals(0L, r.fill.owedFrames)
    }

    @Test
    fun `the invariant holds, the file holds every frame read plus the silence, less what was spliced`() {
        val r = Rig(answer = { if (it == 3) Feed.DROPPED else Feed.QUEUED })
        var read = 0L
        repeat(10) { i ->
            if (i == 4) r.fill.oweUnseen(50_000L)
            r.fill.pay()
            read += 1_024
            r.fill.chunkFed(if (i == 6) Feed.DROPPED else Feed.QUEUED, 1_024)
        }
        r.fill.pay()
        r.fill.pay()

        assertEquals("every frame read or lost is on the file or counted as spliced", read + 50_000L, r.fill.totalFrames + r.fill.splicedFrames + r.fill.owedFrames)
        assertEquals(50_000L - 3 * 1_024L, r.fill.splicedFrames)
        assertEquals(0L, r.fill.owedFrames)
        assertEquals(1_024L, r.fill.filledDroppedFrames)
    }

    @Test
    fun `the spans of silence are on the file's own clock, joined when they touch`() {
        val r = Rig()
        r.fill.chunkFed(Feed.QUEUED, 48_000)
        r.fill.oweUnseen(96_000L)
        r.fill.pay()
        r.fill.chunkFed(Feed.QUEUED, 48_000)
        r.fill.oweUnseen(4_800L)
        r.fill.pay()

        assertEquals(listOf(1_000L to 2_000L, 4_000L to 100L), r.fill.spans().map { it.startMs to it.lengthMs })
    }

    @Test
    fun `the stereo shape is respected, a frame is four bytes`() {
        val r = Rig(bytesPerFrame = 4)
        r.fill.oweUnseen(1_024L)
        r.fill.pay()
        assertEquals(listOf(1_024), r.fed.map { it.frames })
    }
}
