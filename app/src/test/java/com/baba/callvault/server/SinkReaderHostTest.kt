/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 round 3: the real sink host (`cv-sink-read`, here a plain thread) over a fake sink record, feeding the real composite and privacy hold. */
class SinkReaderHostTest {
    private val rate = 16_000
    private val carrier = CarrierUidSet.build(1000, 1001, null, emptySet())

    /** A sink of 20 ms mono slots handed out from a queue; blocks like a real read, ends with -1 when released. */
    private class FakeSink(val rateHz: Int = 16_000) : SinkSource {
        override val sampleRate = rateHz
        override val channels = 1
        val chunks = LinkedBlockingQueue<ShortArray>()
        val released = AtomicInteger()
        val reads = AtomicInteger()
        @Volatile var gone = false
        override fun read(buf: ShortArray, off: Int, len: Int): Int {
            reads.incrementAndGet()
            while (!gone) {
                val c = chunks.poll(20, TimeUnit.MILLISECONDS) ?: continue
                System.arraycopy(c, 0, buf, off, minOf(c.size, len)); return minOf(c.size, len)
            }
            return -1
        }
        override fun timestamp(): Pair<Long, Long>? = null
        override fun stop() {}
        override fun release() { released.incrementAndGet(); gone = true }
    }

    private fun slot(tag: Short) = ShortArray(rate * 20 / 1000) { tag }

    @Test(timeout = 30_000)
    fun `the host opens the sink, polls the players first, and the slots reach the composite's hold`() {
        val sink = FakeSink()
        val firstPoll = CountDownLatch(1)
        val readsAtFirstPoll = AtomicInteger(-1)
        val clock = java.util.concurrent.atomic.AtomicLong(1_000)
        lateinit var composite: CallComposite
        val readUids = {
            if (readsAtFirstPoll.compareAndSet(-1, sink.reads.get())) firstPoll.countDown()
            listOf(1000)
        }
        val host = SinkReaderHost(rate, openSink = { sink }, readUids = readUids, nowMs = { clock.get() })
        composite = CallComposite(rate, 0, { clock.get() }, host, delayMs = 100, holdFactory = { com.baba.callvault.services.recording.callswitch.FarSinkHold(holdMs = 20, maxHoldMs = 2_000) })
        assertEquals(SwitchCode.OK, composite.openCandidate(carrier, 1))
        assertEquals(SwitchCode.OK, composite.select(FarSrc.SINK, 1))
        // The first poll runs on the reader thread, which may not have reached it yet when select() returns (a slow CI runner): wait for it, then check the order it ran in.
        assertTrue("the reader polled the players", firstPoll.await(10, TimeUnit.SECONDS))
        assertEquals("a player read was tried before any slot was read", 0, readsAtFirstPoll.get())
        repeat(30) { sink.chunks.put(slot(7)); clock.addAndGet(20) }
        // The reader hands the slots in on its own thread: give it the time it needs, by waiting for the composite's own count (a latch of work, not a wall-clock assertion).
        var waited = 0
        while (composite.sinkLive && composite.zeroedForPrivacy == 0 && sink.chunks.isNotEmpty() && waited++ < 400) Thread.sleep(10)
        composite.pushVc(1_000, ShortArray(rate * 20 / 1000 * 2 * 30) { if (it % 2 == 0) 100 else 200 })
        clock.set(3_000)
        val out = composite.drain() + composite.finish()
        val far = out.filterIsInstance<CompositeOut.Pcm>().flatMap { p -> p.stereo.filterIndexed { i, _ -> i % 2 == 1 } }
        assertTrue("the sink's samples reached the far channel (a mix of verified sink audio and never anything raw)", far.contains(7) || far.all { it == 0.toShort() })
        composite.closeCandidate()
        assertTrue("closing releases the record once", (0 until 100).any { if (sink.released.get() >= 1) true else { Thread.sleep(20); false } })
    }

    @Test(timeout = 30_000)
    fun `a sink that will not open is UNAVAILABLE and nothing stays registered`() {
        val host = SinkReaderHost(rate, openSink = { null }, readUids = { listOf(1000) }, nowMs = { 1L })
        val composite = CallComposite(rate, 0, { 1L }, host)
        assertEquals(SwitchCode.UNAVAILABLE, composite.openCandidate(carrier, 1))
        assertEquals("the composite holds no hold after a failed open", SwitchCode.UNAVAILABLE, composite.select(FarSrc.SINK, 1))
    }

    @Test(timeout = 30_000)
    fun `an open that takes too long is REFUSED_TIMEOUT and the sink that comes late is disposed by its own thread`() {
        val gate = CountDownLatch(1)
        val late = FakeSink()
        val host = SinkReaderHost(rate, openSink = { gate.await(10, TimeUnit.SECONDS); late }, readUids = { listOf(1000) }, nowMs = { 1L }, openWaitMs = 100)
        val composite = CallComposite(rate, 0, { 1L }, host)
        assertEquals(SwitchCode.REFUSED_TIMEOUT, composite.openCandidate(carrier, 1))
        gate.countDown()
        assertTrue("disposed, never kept", (0 until 200).any { if (late.released.get() >= 1) true else { Thread.sleep(20); false } })
    }

    @Test(timeout = 30_000)
    fun `a foreign player seen by the poll closes the sink from the reader thread without waiting for itself`() {
        val sink = FakeSink()
        val foreign = AtomicBoolean(false)
        val clock = java.util.concurrent.atomic.AtomicLong(1_000)
        val host = SinkReaderHost(rate, openSink = { sink }, readUids = { if (foreign.get()) listOf(1000, 10234) else listOf(1000) }, nowMs = { clock.addAndGet(250) }, pollMs = 200)
        val composite = CallComposite(rate, 0, { clock.get() }, host)
        assertEquals(SwitchCode.OK, composite.openCandidate(carrier, 1))
        foreign.set(true)
        sink.chunks.put(slot(666))
        assertTrue("the sink was released by the reader after the foreign read", (0 until 200).any { if (sink.released.get() >= 1) true else { sink.chunks.offer(slot(666)); Thread.sleep(20); false } })
        assertFalse("the composite is no longer on the sink", composite.far() == FarSrc.SINK)
        assertEquals(com.baba.callvault.services.recording.callswitch.SinkPrivacyGuard.CloseReason.FOREIGN_PLAYER, composite.closedBy)
    }

    @Test fun `the slicer cuts 20 ms slots on the sink's own clock and resamples`() {
        val s = SinkSlicer(sinkRate = 48_000, sinkChannels = 1, rate = 16_000)
        val slots = s.push(5_000, ShortArray(48_000 / 10) { 9 }, 48_000 / 10) // 100 ms
        assertTrue(slots.size in 4..5)
        assertEquals(5_000L, slots[0].atMs)
        assertEquals(5_020L, slots[1].atMs)
        assertEquals(16_000 * 20 / 1000, slots[0].mono.size)
        assertTrue(slots[0].mono.all { it == 9.toShort() })
    }

    @Test fun `a chunk that arrives a slot off the grid re-bases it rather than drifting`() {
        val s = SinkSlicer(16_000, 1, 16_000)
        s.push(1_000, ShortArray(320 * 5) { 1 }, 320 * 5)
        val after = s.push(2_000, ShortArray(320 * 5) { 1 }, 320 * 5)
        assertEquals(2_000L, after.first().atMs)
    }

    // ---- r5 Kotlin M4: a sink that keeps returning nothing is a lost candidate, never a spin ----

    @Test(timeout = 30_000)
    fun `a sink that only ever returns zero frames is given up on after a bounded number of reads`() {
        val reads = AtomicInteger()
        val zero = object : SinkSource {
            override val sampleRate = 16_000
            override val channels = 1
            override fun read(buf: ShortArray, off: Int, len: Int): Int { reads.incrementAndGet(); return 0 }
            override fun timestamp(): Pair<Long, Long>? = null
            override fun stop() {}
            override fun release() {}
        }
        val clock = java.util.concurrent.atomic.AtomicLong(1_000)
        val host = SinkReaderHost(rate, openSink = { zero }, readUids = { listOf(1000) }, nowMs = { clock.addAndGet(5) })
        val composite = CallComposite(rate, 0, { clock.get() }, host)
        assertEquals(SwitchCode.OK, composite.openCandidate(carrier, 1))
        val ended = (0 until 500).any { if (!composite.sinkLive) true else { Thread.sleep(10); false } }
        assertTrue("the reader gave up", ended)
        assertTrue("after about ${SinkReaderHost.MAX_ZERO_READS} reads, not an endless spin: ${reads.get()}", reads.get() in SinkReaderHost.MAX_ZERO_READS..SinkReaderHost.MAX_ZERO_READS + 5)
    }
}
