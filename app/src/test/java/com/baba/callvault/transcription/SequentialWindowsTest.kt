/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C122: a recording whose container declares no length cannot be sought, so it is cut into passes by walking it once,
 * front to back, and handing out a window each time enough audio has piled up. Memory rests on one window.
 *
 * Numbers here are scaled down: 1 kHz mono, 10 s windows, 1 s run-up, 4 s minimum tail.
 */
class SequentialWindowsTest {

    private val rate = 1_000
    private val channels = 1

    private fun windows() = SequentialWindows(windowMs = 10_000L, overlapMs = 1_000L, minTailMs = 4_000L)

    private fun append(sink: PcmShortSink, seconds: Int, fromSample: Int = 0) {
        val buf = ByteBuffer.allocate(seconds * rate * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until seconds * rate) buf.putShort((fromSample + i).toShort())
        buf.flip()
        sink.append(buf, seconds * rate * 2)
    }

    private fun sinkOf(seconds: Int): PcmShortSink = PcmShortSink(1024).also { append(it, seconds) }

    @Test
    fun `nothing is handed out before a window and its minimum tail have piled up`() {
        val w = windows()
        assertFalse(w.ready(sinkOf(13), rate, channels))
        assertTrue(w.ready(sinkOf(14), rate, channels))
    }

    @Test
    fun `the first window starts where the decoder's first output started and keeps all of itself`() {
        val w = windows()
        val window = w.next(sinkOf(14), rate, channels, firstOutMs = 20L)

        assertEquals(20L, window.startMs)
        assertEquals(20L, window.keepFromMs)
        assertEquals(10_020L, window.endMs)
        assertEquals(10_000, window.samples)
    }

    @Test
    fun `after a window the sink keeps only the run-up and the next window continues from it`() {
        val w = windows()
        val sink = sinkOf(14)
        w.next(sink, rate, channels, firstOutMs = 0L)

        // 14 s piled up, 10 s handed out, 1 s run-up kept: 5 s remain.
        assertEquals(5_000, sink.size)
        assertEquals(9_000.toShort(), sink.array[0])
        val second = w.finish(sink, rate, channels, firstOutMs = 0L)
        assertNotNull(second)
        assertEquals(9_000L, second!!.startMs)
        assertEquals(10_000L, second.keepFromMs)
        assertEquals(14_000L, second.endMs)
        assertEquals(5_000, second.samples)
    }

    @Test
    fun `a recording shorter than a window comes out as one whole window at the end`() {
        val w = windows()
        val sink = sinkOf(7)
        assertFalse(w.ready(sink, rate, channels))
        val only = w.finish(sink, rate, channels, firstOutMs = 0L)!!

        assertEquals(0L, only.startMs)
        assertEquals(0L, only.keepFromMs)
        assertEquals(7_000L, only.endMs)
        assertEquals(7_000, only.samples)
    }

    @Test
    fun `an empty decode yields no window`() {
        assertNull(windows().finish(PcmShortSink(16), rate, channels, firstOutMs = 0L))
    }

    @Test
    fun `the kept stretches cover the recording without gaps and the last carries the minimum tail`() {
        val w = windows()
        val sink = PcmShortSink(1024)
        val spans = mutableListOf<Pair<Long, Long>>()
        for (second in 0 until 23) {
            append(sink, 1, second * rate)
            while (w.ready(sink, rate, channels)) {
                val win = w.next(sink, rate, channels, 0L)
                spans += win.keepFromMs to win.endMs
            }
        }
        w.finish(sink, rate, channels, 0L)?.let { spans += it.keepFromMs to it.endMs }

        assertEquals(0L, spans.first().first)
        assertEquals(23_000L, spans.last().second)
        spans.zipWithNext().forEach { (a, b) -> assertEquals("gap or overlap in what is kept", a.second, b.first) }
        assertTrue("tail was ${spans.last().second - spans.last().first} ms", spans.last().second - spans.last().first >= 4_000L)
        assertTrue("expected more than one window", spans.size > 1)
    }

    @Test
    fun `window k starts on the ChunkPlan grid, one run-up before k windows, like a seekable pass`() {
        val w = windows()
        val sink = PcmShortSink(1024)
        val starts = mutableListOf<Long>()
        for (second in 0 until 45) {
            append(sink, 1, second * rate)
            while (w.ready(sink, rate, channels)) starts += w.next(sink, rate, channels, 0L).startMs
        }
        w.finish(sink, rate, channels, 0L)?.let { starts += it.startMs }

        assertEquals((0 until starts.size).map { ChunkPlan.plannedFromMs(it, 1_000L, 10_000L) }, starts)
        assertEquals(listOf(0L, 9_000L, 19_000L, 29_000L, 39_000L), starts)
    }

    @Test
    fun `stereo at another rate sizes the window in frames, not samples`() {
        val w = SequentialWindows(windowMs = 1_000L, overlapMs = 100L, minTailMs = 500L)
        val sink = PcmShortSink(1024)
        val samples = 48_000 * 2 * 2 // 2 s of 48 kHz stereo
        val bytes = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(samples) { bytes.putShort(1) }
        bytes.flip()
        sink.append(bytes, samples * 2)

        val win = w.next(sink, 48_000, 2, 0L)
        assertEquals(48_000 * 2, win.samples)
        assertEquals(1_000L, win.endMs)
    }

    @Test
    fun `dropping the front of a sink keeps the rest in order`() {
        val sink = sinkOf(3)
        sink.dropFront(1_000)
        assertEquals(2_000, sink.size)
        assertEquals(1_000.toShort(), sink.array[0])
        assertEquals(2_999.toShort(), sink.array[1_999])
    }
}
