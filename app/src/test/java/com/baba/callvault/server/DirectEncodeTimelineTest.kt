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
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #571: audio the capture lost (a full queue, a chunk the codec refused) must come out of the encoder as silence of the same
 * length, so the file stays on the call's clock. The loop under test is the production [DirectEncodeLoop] over the production queue and
 * pump; only the codec is a fake that records what it was given.
 */
class DirectEncodeTimelineTest {

    private class Input(val ptsUs: Long, val frames: Int, val allZero: Boolean)

    private class RecordingIo : EncoderIo {
        val inputs = ArrayList<Input>()
        var denyFrom = Int.MAX_VALUE
        var denyCalls = 0
        override fun dequeueInput(timeoutUs: Long): Int {
            if (inputs.size >= denyFrom && denyCalls < 4) { denyCalls++; return -1 }
            return 0
        }
        override fun queueInput(index: Int, data: ByteArray, length: Int, ptsUs: Long) {
            inputs += Input(ptsUs, length / 2, (0 until length).all { data[it].toInt() == 0 })
        }
        override fun queueEos(index: Int) {}
        override fun dequeueOutput(timeoutUs: Long): OutputEvent = OutputEvent.TryAgain
        override fun startMuxer() {}
        override fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean) {}
        override fun stopCodec() {}
        override fun releaseCodec() {}
        override fun stopMuxer() {}
        override fun releaseMuxer() {}
    }

    private fun stereoChunk() = ByteArray(4096) { 1 }
    private fun us(frames: Long) = frames * 1_000_000L / 48_000L

    private fun loop(queue: CaptureChunkQueue, io: RecordingIo, finished: AtomicBoolean, sideTick: () -> Unit = {}) =
        DirectEncodeLoop(
            queue, EncoderPump(io), captureChannels = 2, encodeChannels = 1, liveRun = LiveCaptureZeroRun.begin(),
            readerFinished = { finished.get() }, faults = DebugFaults.NONE, sideTick = sideTick,
        )

    private fun waitUntilDrained(queue: CaptureChunkQueue) {
        val end = System.nanoTime() + 5_000_000_000L
        while (queue.depth > 0 && System.nanoTime() < end) Thread.sleep(2)
        Thread.sleep(20)
    }

    @Test
    fun `a full queue leaves silence of the lost length and the next chunk is at its true position`() {
        val queue = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 4)
        val io = RecordingIo()
        val finished = AtomicBoolean(false)
        repeat(6) { queue.offer(stereoChunk(), 4096) }
        assertEquals("two chunks did not fit", 2L, queue.droppedChunks)
        val worker = Thread { loop(queue, io, finished).run() }.also { it.start() }
        waitUntilDrained(queue)

        queue.offer(stereoChunk(), 4096)
        finished.set(true)
        queue.close()
        worker.join(10_000)

        assertEquals("7 chunks of 1024 frames were read, so the file must hold them all", 7 * 1024L, io.inputs.sumOf { it.frames.toLong() })
        val last = io.inputs.last()
        assertEquals("the chunk after the loss is at 6 chunks of audio, not 4", us(6 * 1024L), last.ptsUs)
        assertTrue("the lost span is zeros", io.inputs.filter { it.allZero }.sumOf { it.frames } == 2 * 1024)
    }

    @Test
    fun `a chunk the codec refuses is paid back as silence before the next chunk`() {
        val queue = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 8)
        val io = RecordingIo().also { it.denyFrom = 1 }
        val finished = AtomicBoolean(false)
        repeat(3) { queue.offer(stereoChunk(), 4096) }
        finished.set(true)
        queue.close()

        loop(queue, io, finished).run()

        assertEquals("three chunks were read; one was refused and must come back as zeros", 3 * 1024L, io.inputs.sumOf { it.frames.toLong() })
        assertEquals("the third chunk is after two chunks of time", us(2 * 1024L), io.inputs.last().ptsUs)
        assertTrue(io.inputs.any { it.allZero && it.frames == 1024 })
    }

    @Test
    fun `a healthy run feeds each chunk once at its own position and writes no silence`() {
        val queue = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 8)
        val io = RecordingIo()
        val finished = AtomicBoolean(false)
        repeat(5) { queue.offer(stereoChunk(), 4096) }
        finished.set(true)
        queue.close()

        loop(queue, io, finished).run()

        assertEquals(List(5) { us(it * 1024L) }, io.inputs.map { it.ptsUs })
        assertTrue(io.inputs.none { it.allZero })
    }

    @Test
    fun `a gap-only entry is silence on the file and a gap to the meter, not a run of zeros`() {
        val queue = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 200)
        val io = RecordingIo()
        val finished = AtomicBoolean(false)
        repeat(47) { queue.offer(stereoChunk(), 4096) }
        queue.addGap(96_000L, CaptureChunkQueue.GapKind.DEAD)
        repeat(47) { queue.offer(stereoChunk(), 4096) }
        finished.set(true)
        queue.close()

        val result = loop(queue, io, finished).run()

        assertEquals("94 chunks and 2 s of silence", 94 * 1024L + 96_000L, io.inputs.sumOf { it.frames.toLong() })
        val levels = CaptureLevels.parse(result.levelsLine)!!
        assertTrue("no zero run: ${levels.line()}", levels.recoveredZeroMs <= 0L)
        val track = levels.track!!
        assertTrue("the silence is GAP windows: ${track.gapWindows(0, track.windows)}", track.gapWindows(0, track.windows) >= 15)
    }

    @Test
    fun `the side tick runs on every pass of the encode loop, even with nothing to encode`() {
        val queue = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 10)
        val finished = AtomicBoolean(false)
        val ticks = java.util.concurrent.atomic.AtomicInteger()
        val t = Thread { loop(queue, RecordingIo(), finished) { ticks.incrementAndGet() }.run() }
        t.start()
        Thread.sleep(450)
        finished.set(true)
        queue.close()
        t.join(5_000)

        assertTrue("passes while idle: ${ticks.get()}", ticks.get() >= 3)
    }

    @Test
    fun `a side tick that throws never stops the encoding`() {
        val queue = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 50)
        val io = RecordingIo()
        val finished = AtomicBoolean(false)
        repeat(5) { queue.offer(stereoChunk(), 4096) }
        finished.set(true)
        queue.close()

        loop(queue, io, finished) { throw IllegalStateException("binder") }.run()

        assertEquals(5 * 1024L, io.inputs.sumOf { it.frames.toLong() })
    }
}
