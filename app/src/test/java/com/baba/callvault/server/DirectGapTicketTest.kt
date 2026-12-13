/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.encoder.EncoderIo
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.OutputEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #569 r4, design §5.2 (T31 to T33e): a gap whose size is not decided yet is queued as a ticket; the reader resolves it and the
 * encoder may abandon it, and exactly one of them wins. Every wait here is a latch or a join with a timeout.
 */
class DirectGapTicketTest {
    private class Input(val ptsUs: Long, val frames: Int, val allZero: Boolean)

    private class RecordingIo : EncoderIo {
        val inputs = java.util.Collections.synchronizedList(ArrayList<Input>())
        override fun dequeueInput(timeoutUs: Long): Int = 0
        override fun queueInput(index: Int, data: ByteArray, length: Int, ptsUs: Long) { inputs += Input(ptsUs, length / 2, (0 until length).all { data[it].toInt() == 0 }) }
        override fun queueEos(index: Int) {}
        override fun dequeueOutput(timeoutUs: Long): OutputEvent = OutputEvent.TryAgain
        override fun startMuxer() {}
        override fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean) {}
        override fun stopCodec() {}
        override fun releaseCodec() {}
        override fun stopMuxer() {}
        override fun releaseMuxer() {}
    }

    private fun chunk() = ByteArray(4096) { 1 }
    private fun us(frames: Long) = frames * 1_000_000L / 48_000L

    private fun loop(queue: CaptureChunkQueue, io: RecordingIo, finished: AtomicBoolean, stopping: () -> Boolean = { false }) =
        DirectEncodeLoop(
            queue, EncoderPump(io), captureChannels = 2, encodeChannels = 1, liveRun = LiveCaptureZeroRun.begin(),
            readerFinished = { finished.get() }, faults = DebugFaults.NONE, stopping = stopping,
        )

    private fun join(t: Thread) { t.join(15_000); assertFalse("the encoder must have finished", t.isAlive) }

    @Test
    fun `T32 a ticket is decided exactly once, whichever side comes first, and the frames are seen only after RESOLVED`() {
        repeat(200) {
            val ticket = CaptureChunkQueue.GapTicket(1_500L, 0L)
            val wins = AtomicInteger()
            val start = CountDownLatch(1)
            val reader = Thread { start.await(); if (ticket.tryResolve(777L)) wins.incrementAndGet() }
            val encoder = Thread { start.await(); if (ticket.tryAbandon()) wins.incrementAndGet() }
            reader.start(); encoder.start(); start.countDown()
            reader.join(5_000); encoder.join(5_000)
            assertEquals("one side decided it", 1, wins.get())
            assertFalse(ticket.isPending)
            if (ticket.isResolved) assertEquals(777L, ticket.frames)
        }
    }

    @Test
    fun `T32b resolving after an abandon changes nothing and is not counted in the queue's totals`() {
        val queue = DirectCaptureConfig.newQueue(2, 16)
        val ticket = queue.addPendingGap(1_000L, 0L)!!
        assertTrue(ticket.tryAbandon())
        assertFalse("the reader lost the CAS", queue.resolveTicket(ticket, 40_000L))
        assertEquals(0L, queue.gapFrames(CaptureChunkQueue.GapKind.DEAD))
        assertFalse(ticket.isResolved)
    }

    @Test
    fun `T33 a ticket that is never decided ends at once on a stop, and the encoder writes nothing for it`() {
        val queue = DirectCaptureConfig.newQueue(2, 64)
        val io = RecordingIo()
        queue.offer(chunk(), 4096)
        val ticket = queue.addPendingGap(2_000L, 0L)!!
        queue.offer(chunk(), 4096)
        val started = System.nanoTime()
        val worker = Thread { loop(queue, io, AtomicBoolean(true), stopping = { true }).run() }.also { it.start() }
        queue.close()
        join(worker)

        assertTrue("it did not sit out the bound: ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 3_000_000_000L)
        assertTrue("abandoned by the encoder", !ticket.isPending && !ticket.isResolved)
        assertEquals("two chunks of audio and nothing for the gap", 2 * 1024L, io.inputs.sumOf { it.frames.toLong() })
    }

    @Test
    fun `T33b a ticket resolved while the encoder waits becomes silence before the next chunk, which keeps its true position`() {
        val queue = DirectCaptureConfig.newQueue(2, 64)
        val io = RecordingIo()
        val finished = AtomicBoolean(false)
        queue.offer(chunk(), 4096)
        val ticket = queue.addPendingGap(1_000L, 0L)!!
        queue.offer(chunk(), 4096)
        val worker = Thread { loop(queue, io, finished).run() }.also { it.start() }
        Thread.sleep(250) // the encoder is at the ticket by now
        assertTrue(queue.resolveTicket(ticket, 20_000L))
        finished.set(true)
        queue.close()
        join(worker)

        assertEquals(2 * 1024L + 20_000L, io.inputs.sumOf { it.frames.toLong() })
        assertEquals("the chunk after the gap is at the first chunk plus the gap", us(1024L + 20_000L), io.inputs.last().ptsUs)
        assertEquals(20_000L, queue.gapFrames(CaptureChunkQueue.GapKind.DEAD))
    }

    @Test
    fun `T33c a reader that decides after the encoder gave up is told so, and the line would say late-encoder`() {
        val queue = DirectCaptureConfig.newQueue(2, 64)
        val ticket = queue.addPendingGap(1_000L, 0L)!!
        val io = RecordingIo()
        val worker = Thread { loop(queue, io, AtomicBoolean(true), stopping = { true }).run() }.also { it.start() }
        queue.close()
        join(worker)
        assertFalse("the reader lost", queue.resolveTicket(ticket, 10_000L))
        assertEquals(0L, queue.gapFrames(CaptureChunkQueue.GapKind.DEAD))
    }

    @Test
    fun `T33d a queue that carries no gaps never makes a ticket, so the takeover feed is untouched`() {
        val queue = CaptureChunkQueue(4096, 16, carryGaps = false)
        assertNull(queue.addPendingGap(1_000L, 0L))
        val closed = DirectCaptureConfig.newQueue(2, 16).also { it.close() }
        assertNull("a closed queue makes none", closed.addPendingGap(1_000L, 0L))
        val full = DirectCaptureConfig.newQueue(2, 2).also { it.offer(chunk(), 4096); it.offer(chunk(), 4096) }
        assertNull("a full queue makes none", full.addPendingGap(1_000L, 0L))
    }

    @Test
    fun `T33e a deep queue shortens the wait, so the queue cannot overflow while the encoder waits`() {
        val queue = DirectCaptureConfig.newQueue(2, DirectCaptureConfig.QUEUE_CAPACITY_CHUNKS)
        val ticket = queue.addPendingGap(2_500L, 0L)!!
        repeat(DirectCaptureConfig.QUEUE_CAPACITY_CHUNKS - 10) { queue.offer(chunk(), 4096) }
        val io = RecordingIo()
        val started = System.nanoTime()
        val worker = Thread { loop(queue, io, AtomicBoolean(false)).run() }.also { it.start() }
        val deadline = System.nanoTime() + 3_000_000_000L
        while (ticket.isPending && System.nanoTime() < deadline) Thread.sleep(5)
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        queue.close()
        worker.interrupt()
        join(worker)

        assertFalse("with no room beside it the encoder does not wait the full bound: $tookMs ms", ticket.isPending)
        assertTrue("took $tookMs ms", tookMs < 2_000L)
    }

    @Test
    fun `a ticket entry waits the encoder in order behind the audio already queued`() {
        val queue = DirectCaptureConfig.newQueue(2, 16)
        queue.offer(chunk(), 4096)
        queue.addPendingGap(500L, 0L)!!
        queue.offer(chunk(), 4096)
        val first = queue.take(0)!!
        assertEquals(4096, first.length)
        val gap = queue.take(0)!!
        assertEquals("the ticket entry carries no bytes", 0, gap.length)
        assertTrue(gap.ticket != null)
        assertEquals(4096, queue.take(0)!!.length)
    }
}
