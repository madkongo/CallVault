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

/** BabApps #571: with `carryGaps` on (the direct capture only) a chunk the queue dropped, and a span the reader knows was lost, travel to the encoder as a number of frames, so it can write silence of that length. */
class CaptureChunkQueueGapTest {

    private fun chunk(n: Int = 4096) = ByteArray(n) { 1 }

    @Test
    fun `with carryGaps off a drop leaves no gap, as before`() {
        val q = CaptureChunkQueue(4096, 2)
        q.offer(chunk(), 4096); q.offer(chunk(), 4096)
        assertFalse(q.offer(chunk(), 4096))
        q.take(0)!!.also { q.recycle(it) }
        q.offer(chunk(), 4096)
        q.take(0)!!.also { q.recycle(it) }
        val last = q.take(0)!!
        assertEquals(0L, last.gapBefore)
        q.close()
        assertEquals(0L, q.tailGap)
    }

    @Test
    fun `with carryGaps on the next chunk after a drop carries the dropped frames`() {
        val q = CaptureChunkQueue(4096, 2, carryGaps = true, frameBytes = 4)
        q.offer(chunk(), 4096); q.offer(chunk(), 4096)
        assertFalse(q.offer(chunk(), 4096))
        assertFalse(q.offer(chunk(2048), 2048))
        q.take(0)!!.also { assertEquals(0L, it.gapBefore); q.recycle(it) }
        assertTrue(q.offer(chunk(), 4096))
        q.take(0)!!.also { assertEquals(0L, it.gapBefore); q.recycle(it) }
        val carried = q.take(0)!!
        assertEquals("1024 + 512 frames were dropped before this chunk", 1536L, carried.gapBefore)
        assertEquals(4096, carried.length)
    }

    @Test
    fun `a gap added with nothing pending is an entry of its own, in order between the chunks`() {
        val q = CaptureChunkQueue(4096, 8, carryGaps = true, frameBytes = 4)
        q.offer(chunk(), 4096)
        q.addGap(48_000L, CaptureChunkQueue.GapKind.DEAD)
        q.offer(chunk(), 4096)
        val a = q.take(0)!!
        val gap = q.take(0)!!
        val b = q.take(0)!!
        assertEquals(4096, a.length)
        assertEquals(0, gap.length)
        assertEquals(48_000L, gap.gapBefore)
        assertEquals(4096, b.length)
        assertEquals(0L, b.gapBefore)
    }

    @Test
    fun `a gap added to a full queue is kept and carried by the next chunk, never lost`() {
        val q = CaptureChunkQueue(4096, 2, carryGaps = true, frameBytes = 4)
        q.offer(chunk(), 4096); q.offer(chunk(), 4096)
        q.addGap(9_600L, CaptureChunkQueue.GapKind.DEAD)
        q.take(0)!!.also { q.recycle(it) }
        q.take(0)!!.also { q.recycle(it) }
        q.offer(chunk(), 4096)
        assertEquals(9_600L, q.take(0)!!.gapBefore)
    }

    @Test
    fun `whatever is still pending when the queue closes is the tail gap`() {
        val q = CaptureChunkQueue(4096, 1, carryGaps = true, frameBytes = 4)
        q.offer(chunk(), 4096)
        assertFalse(q.offer(chunk(), 4096))
        q.addGap(100L, CaptureChunkQueue.GapKind.DEAD)
        q.close()
        assertEquals(1024L + 100L, q.tailGap)
    }

    @Test
    fun `gap totals are counted by kind`() {
        val q = CaptureChunkQueue(4096, 8, carryGaps = true, frameBytes = 4)
        q.addGap(100L, CaptureChunkQueue.GapKind.DEAD)
        q.addGap(40L, CaptureChunkQueue.GapKind.COMPOSITE)
        assertEquals(100L, q.gapFrames(CaptureChunkQueue.GapKind.DEAD))
        assertEquals(40L, q.gapFrames(CaptureChunkQueue.GapKind.COMPOSITE))
        assertEquals(0L, q.gapFrames(CaptureChunkQueue.GapKind.DROP))
    }
}
