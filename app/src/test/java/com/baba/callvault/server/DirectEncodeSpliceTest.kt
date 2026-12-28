/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.server.encoder.EncoderIo
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.OutputEvent
import com.baba.callvault.services.recording.verdict.CallFacts
import com.baba.callvault.services.recording.verdict.CallVerdict
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.services.recording.verdict.Connection
import com.baba.callvault.services.recording.verdict.FinishState
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #569 r7, design D14 and D17 (T56, T59a, T59b): call time that is not in the file is marked as GAP windows by the encoder, whether a
 * wedged codec gave it up, a full queue held the marker back, or the marker was still pending when the queue closed. The production queue,
 * encode loop, fill and meter; only the codec is a fake.
 */
class DirectEncodeSpliceTest {

    /** Takes the first [accept] inputs, then never frees an input buffer again (a wedged codec). */
    private class WedgingIo(private val accept: Int) : EncoderIo {
        var frames = 0L
        private var taken = 0
        override fun dequeueInput(timeoutUs: Long): Int = if (taken < accept) 0 else -1
        override fun queueInput(index: Int, data: ByteArray, length: Int, ptsUs: Long) { taken++; frames += length / 2 }
        override fun queueEos(index: Int) {}
        override fun dequeueOutput(timeoutUs: Long): OutputEvent = OutputEvent.TryAgain
        override fun startMuxer() {}
        override fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean) {}
        override fun stopCodec() {}
        override fun releaseCodec() {}
        override fun stopMuxer() {}
        override fun releaseMuxer() {}
    }

    private fun stereoChunk() = ByteArray(4096) { 64 }

    private fun run(queue: CaptureChunkQueue, io: EncoderIo, pumpNow: () -> Long = { System.nanoTime() / 1_000_000L }): CaptureLevels {
        val result = DirectEncodeLoop(
            queue, EncoderPump(io, pumpNow), captureChannels = 2, encodeChannels = 1, liveRun = LiveCaptureZeroRun.begin(),
            readerFinished = { true }, faults = DebugFaults.NONE,
        ).run()
        return CaptureLevels.parse(result.levelsLine)!!
    }

    private fun verdict(levels: CaptureLevels) = CallVerdict.judge(
        CallFacts(path = CapturePath.DIRECT, finish = FinishState.FINALISED, sizeBytes = 100_000L, track = levels.track!!, connection = Connection.Yes(0L)),
    )

    @Test
    fun `T56 silence a wedged codec gave up on is marked as GAP windows, so the call is never Verified`() {
        val queue = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 16)
        queue.offer(stereoChunk(), 4096)
        queue.addGap(48_000L, CaptureChunkQueue.GapKind.DEAD) // 1 s nobody saw
        queue.close()
        var t = 0L

        val levels = run(queue, WedgingIo(accept = 1)) { t += 500L; t }

        val track = levels.track!!
        assertEquals("1 s missing from the file is 10 GAP windows: ${track.line()}", 10, track.gapWindows(0, track.windows))
        assertEquals("the file holds only the chunk the codec took", 21L, levels.millis)
        assertNotEquals(CallOutcome.Verified, verdict(levels))
    }

    @Test
    fun `T59a a marker added while the queue is full rides on the next entry, and its GAP windows are all there after the drain`() {
        val queue = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 4)
        repeat(4) { queue.offer(stereoChunk(), 4096) }
        queue.addSplice(48_000L) // full: it must wait for the next entry, never be dropped
        queue.offer(ByteArray(4096), 4096) // dropped (full): its frames become a gap the next entry carries
        val finished = AtomicBoolean(false)
        val levels = arrayOfNulls<CaptureLevels>(1)
        val t = Thread { levels[0] = run(queue, WedgingIo(accept = Int.MAX_VALUE)); finished.set(true) }
        t.start()
        val end = System.nanoTime() + 5_000_000_000L
        while (queue.depth > 0 && System.nanoTime() < end) Thread.sleep(2)
        queue.offer(stereoChunk(), 4096)
        queue.close()
        t.join(10_000)

        assertTrue("the encode loop ended", finished.get())
        val track = levels[0]!!.track!!
        val gaps = track.gapWindows(0, track.windows)
        assertTrue("1 s of marked time is about 10 GAP windows (where the window edge falls): ${track.line()}", gaps in 9..11)
        assertEquals("the file length counts audio and the dropped chunk's silence, not the marker", (6 * 1024L) * 1000L / 48_000L, levels[0]!!.millis)
    }

    @Test
    fun `T59b a marker still pending when the queue closes is applied after the drain`() {
        val queue = DirectCaptureConfig.newQueue(captureChannels = 2, capacityChunks = 4)
        repeat(4) { queue.offer(stereoChunk(), 4096) }
        queue.addSplice(48_000L)
        queue.close()

        val levels = run(queue, WedgingIo(accept = Int.MAX_VALUE))

        val track = levels.track!!
        assertTrue("the pending marker became the tail's: ${track.line()}", track.gapWindows(0, track.windows) >= 9)
        assertEquals((4 * 1024L) * 1000L / 48_000L, levels.millis)
    }
}
