package com.baba.callvault.server.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stuck-encoder loops (BabApps #432, #205). Every loop the pump runs ends within its bound, whatever the codec does, and
 * the result says what did not happen (no EOS, a wedged feed, a muxer stop that threw) instead of calling the file finished.
 */
class EncoderPumpTest {

    /** A fake codec on a fake clock: each timed dequeue moves the clock on by its timeout, as a real one would. */
    private class FakeIo(
        var freeInputs: Boolean = true,
        var emitsEos: Boolean = true,
        var muxStopThrows: Boolean = false,
        var formatFirst: Boolean = true,
    ) : EncoderIo {
        var nowMs = 0L
        var queued = 0
        var eosQueued = false
        var written = 0
        var muxerStarted = false
        var codecStopped = false
        var codecReleased = false
        var muxerStopped = false
        var muxerReleased = false
        private var pendingOut = 0
        private var formatSent = false
        private var eosSent = false

        override fun dequeueInput(timeoutUs: Long): Int {
            if (freeInputs) return 0
            nowMs += timeoutUs / 1000
            return -1
        }

        override fun queueInput(index: Int, data: ByteArray, length: Int, ptsUs: Long) { queued++; pendingOut++ }

        override fun queueEos(index: Int) { eosQueued = true }

        override fun dequeueOutput(timeoutUs: Long): OutputEvent {
            if (formatFirst && !formatSent) { formatSent = true; return OutputEvent.FormatChanged }
            if (pendingOut > 0) { pendingOut--; return OutputEvent.Buffer(1, size = 100, config = false, eos = false) }
            if (eosQueued && emitsEos && !eosSent) { eosSent = true; return OutputEvent.Buffer(2, size = 0, config = false, eos = true) }
            nowMs += timeoutUs / 1000
            return OutputEvent.TryAgain
        }

        override fun startMuxer() { muxerStarted = true }
        override fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean) { if (toMuxer && size > 0 && !config) written++ }
        override fun stopCodec() { codecStopped = true }
        override fun releaseCodec() { codecReleased = true }
        override fun stopMuxer() {
            if (!muxerStarted) throw IllegalStateException("muxer never started")
            if (muxStopThrows) throw IllegalStateException("stop failed")
            muxerStopped = true
        }
        override fun releaseMuxer() { muxerReleased = true }
    }

    private fun pump(io: FakeIo) = EncoderPump(io, now = { io.nowMs })

    @Test
    fun `a healthy codec queues, writes, reaches EOS and the muxer stops`() {
        val io = FakeIo()
        val p = pump(io)
        assertEquals(EncoderPump.Feed.QUEUED, p.feed(ByteArray(10), 10, 0L))
        val end = p.finish()
        assertTrue(end.eosReached)
        assertTrue(end.muxStopOk)
        assertFalse(end.wedged)
        assertEquals(FinishLine.State.FINALISED, end.state)
        assertTrue(io.codecStopped && io.codecReleased && io.muxerStopped && io.muxerReleased)
        assertEquals(1, io.written)
    }

    @Test
    fun `a codec that never frees an input buffer reports WEDGED within the feed bound and later chunks are not waited for`() {
        val io = FakeIo(freeInputs = false)
        val p = pump(io)
        assertEquals(EncoderPump.Feed.WEDGED, p.feed(ByteArray(10), 10, 0L))
        assertTrue("the feed waited ${io.nowMs} ms", io.nowMs <= EncoderPump.FEED_WEDGE_MS + 50)
        val before = io.nowMs
        assertEquals(EncoderPump.Feed.WEDGED, p.feed(ByteArray(10), 10, 0L))
        assertEquals("a wedged pump does not wait again", before, io.nowMs)
        val end = p.finish()
        assertTrue(end.wedged)
        assertFalse("EOS could not be queued", end.eosReached)
        assertTrue("the EOS queue and drain are bounded too: ${io.nowMs - before} ms",
            io.nowMs - before <= EncoderPump.EOS_QUEUE_MS + EncoderPump.EOS_DRAIN_MS + 200)
        assertEquals(FinishLine.State.FINALISED, end.state)
        assertFalse(end.confirmed)
    }

    @Test
    fun `a codec that never emits EOS ends the drain after EOS_DRAIN_MS and is not confirmed`() {
        val io = FakeIo(emitsEos = false)
        val p = pump(io)
        p.feed(ByteArray(10), 10, 0L)
        val end = p.finish()
        assertFalse(end.eosReached)
        assertTrue(io.nowMs <= EncoderPump.EOS_DRAIN_MS + 200)
        assertFalse(end.confirmed)
        assertTrue("the trailer is still written", io.muxerStopped)
    }

    @Test
    fun `a muxer stop that throws is reported as mux threw and the state is FAILED`() {
        val io = FakeIo(muxStopThrows = true)
        val p = pump(io)
        p.feed(ByteArray(10), 10, 0L)
        val end = p.finish()
        assertFalse(end.muxStopOk)
        assertEquals(FinishLine.State.FAILED, end.state)
        assertFalse(end.confirmed)
        assertTrue("released even after a failed stop", io.muxerReleased && io.codecReleased)
    }

    @Test
    fun `a muxer that never started is not a finished file`() {
        val io = FakeIo(formatFirst = false, emitsEos = false)
        val p = pump(io)
        val end = p.finish()
        assertFalse(end.muxStopOk)
        assertEquals(FinishLine.State.FAILED, end.state)
    }

    @Test
    fun `a bounded feed drops the chunk after its attempts without calling the codec wedged`() {
        val io = FakeIo(freeInputs = false)
        val p = pump(io)
        assertEquals(EncoderPump.Feed.DROPPED, p.feed(ByteArray(10), 10, 0L, maxAttempts = 3))
        assertEquals(1L, p.droppedChunks)
        assertFalse(p.isWedged)
        io.freeInputs = true
        assertEquals(EncoderPump.Feed.QUEUED, p.feed(ByteArray(10), 10, 0L, maxAttempts = 3))
    }
}
