package com.baba.callvault.server

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 slice (c): the recorder's two streaming threads, with a scripted record and recording streams. */
class TakeoverFeedTest {

    private val rate = 48_000
    private val chunkFrames = 1_920 // 40 ms
    private val chunkBytes = chunkFrames * 2 // mono

    private class Log {
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val pcm = java.io.ByteArrayOutputStream()
        val ctl = java.io.ByteArrayOutputStream()
        @Volatile var pcmClosed = false
        @Volatile var ctlClosed = false
    }

    private fun pcmStream(log: Log, failAfterBytes: Int = Int.MAX_VALUE, block: CountDownLatch? = null) = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            block?.await(10, TimeUnit.SECONDS)
            if (log.pcm.size() >= failAfterBytes) throw IOException("EPIPE")
            synchronized(log) { log.pcm.write(b, off, len); log.lines += "pcm:$len" }
        }
        override fun close() { log.pcmClosed = true }
    }

    private fun ctlStream(log: Log) = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            synchronized(log) { log.ctl.write(b, off, len); log.lines += "ctl:" + TakeoverCtl.decode(b.copyOfRange(off, off + len)) }
        }
        override fun close() { log.ctlClosed = true }
    }

    /** Hands out [chunks] chunks of a counting pattern, then [then] (an error code), or blocks on [gate] first. */
    private class FakeRecord(private val chunks: Int, private val chunkBytes: Int, private val then: Int = -1, private val gate: CountDownLatch? = null) : TakeoverRecord {
        override val audioSessionId = 5
        override val bufferSizeInFrames = 19_200
        val released = AtomicInteger()
        @Volatile var gone = false
        private var n = 0
        override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
            gate?.let { it.await(10, TimeUnit.SECONDS); if (gone) return -1 }
            if (gone) return -1
            if (n >= chunks) return then
            for (i in 0 until chunkBytes) buffer[offset + i] = (n + 1).toByte()
            n++
            return chunkBytes
        }
        override fun timestamp(): TakeoverTimestamp? = null
        override fun stop() {}
        override fun release() { released.incrementAndGet(); gone = true; gate?.countDown() }
    }

    private class Rig(val record: FakeRecord, nanoClock: () -> Long = System::nanoTime) {
        val log = Log()
        val ended = CountDownLatch(1)
        val endedCount = AtomicInteger()
        val trace = TakeoverTrace()
        val feed = TakeoverFeed(trace, onEnded = { endedCount.incrementAndGet(); ended.countDown() }, nanoClock = nanoClock, boottimeNanos = { 1_000_000_000L })
    }

    private fun Rig.begin(pcm: OutputStream, ctl: OutputStream) {
        assertTrue(feed.install(record) { true })
        feed.startStreams(record, rate, 1, pcm, ctl)
    }

    private fun Rig.awaitClosed() {
        assertTrue("both ends closed", (0 until 200).any { if (log.pcmClosed && log.ctlClosed) true else { Thread.sleep(25); false } })
    }

    private fun events(log: Log): List<TakeoverCtl.Event> {
        val d = TakeoverCtl.Decoder(); val b = log.ctl.toByteArray()
        return d.feed(b, b.size)
    }

    @Test
    fun `FIRST comes before any PCM, the PCM is byte-exact, END follows it, both ends close, the record is released once`() {
        val r = Rig(FakeRecord(chunks = 5, chunkBytes = chunkBytes, then = -1))
        r.begin(pcmStream(r.log), ctlStream(r.log))
        assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
        val ev = events(r.log)
        assertTrue(ev.first() is TakeoverCtl.Event.First)
        assertEquals(rate, (ev.first() as TakeoverCtl.Event.First).rate)
        assertEquals(TakeoverCtl.Event.End(5L * chunkFrames, TakeoverCtl.EndReason.READ_ERROR), ev.last())
        val firstPcm = r.log.lines.indexOfFirst { it.startsWith("pcm:") }
        assertTrue("FIRST was written before the first PCM byte", r.log.lines.indexOfFirst { it.startsWith("ctl:First") } < firstPcm)
        val expected = ByteArray(5 * chunkBytes) { i -> (i / chunkBytes + 1).toByte() }
        assertEquals("no header or control byte reaches the PCM pipe", expected.toList(), r.log.pcm.toByteArray().toList())
        assertEquals(1, r.record.released.get()); assertEquals(1, r.endedCount.get())
    }

    @Test
    fun `a stop while the reader waits releases the record at once and ends with END(STOP)`() {
        val gate = CountDownLatch(1)
        val r = Rig(FakeRecord(chunks = 0, chunkBytes = chunkBytes, gate = gate))
        r.begin(pcmStream(r.log), ctlStream(r.log))
        r.feed.stop()
        assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
        val last = events(r.log).last()
        assertEquals(TakeoverCtl.EndReason.STOP, (last as TakeoverCtl.Event.End).reason)
        assertEquals(1, r.record.released.get()); assertEquals(1, r.endedCount.get())
        r.feed.stop() // idempotent
        assertEquals(1, r.endedCount.get())
    }

    @Test
    fun `EPIPE on the PCM pipe ends it as APP_GONE, releases the record and frees the recorder`() {
        val r = Rig(FakeRecord(chunks = 20_000_000, chunkBytes = chunkBytes))
        r.begin(pcmStream(r.log, failAfterBytes = 2 * chunkBytes), ctlStream(r.log))
        assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
        assertTrue(r.trace.dump().contains("FEED_END;APP_GONE"))
        assertEquals(1, r.record.released.get())
    }

    @Test
    fun `a stalled pipe drops chunks past the queue, each drop is a DROP gap at the frame where it fell, and nothing blocks the reader`() {
        val block = CountDownLatch(1)
        val total = TakeoverFeed.QUEUE_CHUNKS + 40
        val r = Rig(FakeRecord(chunks = total, chunkBytes = chunkBytes, then = -1))
        // the reader's clock stands still, so no overrun is reported: only the drops
        r.begin(pcmStream(r.log, block = block), ctlStream(r.log))
        Thread.sleep(300) // the reader has run through every chunk while the writer waits on its first write
        block.countDown()
        assertTrue(r.ended.await(15, TimeUnit.SECONDS)); r.awaitClosed()
        val drops = events(r.log).filterIsInstance<TakeoverCtl.Event.Gap>().filter { it.kind == TakeoverCtl.GapKind.DROP }
        assertTrue("some chunks were dropped: ${drops.size}", drops.isNotEmpty())
        assertTrue(drops.all { it.frames == chunkFrames.toLong() })
        val kept = r.log.pcm.size() / chunkBytes
        assertEquals("every chunk is either in the pipe or a DROP gap", total, kept + drops.size)
    }

    @Test
    fun `lost audio is a GAP written before the PCM that follows it, at the stream frame where it fell`() {
        // the clock runs 1 s while the reader reads only 40 ms chunks: the 3rd read finds a 1 s deficit beyond the ring
        val times = longArrayOf(0L /* the run's start */, 0L, 40_000_000L, 2_040_000_000L, 2_080_000_000L)
        var i = 0
        val r = Rig(FakeRecord(chunks = 4, chunkBytes = chunkBytes), nanoClock = { times[minOf(i++, times.size - 1)] })
        r.begin(pcmStream(r.log), ctlStream(r.log))
        assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
        val gap = events(r.log).filterIsInstance<TakeoverCtl.Event.Gap>().single { it.kind == TakeoverCtl.GapKind.OVERRUN }
        assertEquals("fell after 2 chunks were queued", 2L * chunkFrames, gap.streamFrame)
        assertTrue(gap.frames > 60_000L)
        val gapAt = r.log.lines.indexOfFirst { it.startsWith("ctl:Gap") }
        val pcmBefore = r.log.lines.take(gapAt).count { it.startsWith("pcm:") }
        assertEquals("exactly the 2 chunks before it were written first", 2, pcmBefore)
    }

    @Test
    fun `a read that keeps returning nothing ends as a read error instead of spinning`() {
        val r = Rig(FakeRecord(chunks = 0, chunkBytes = chunkBytes, then = 0))
        r.begin(pcmStream(r.log), ctlStream(r.log))
        assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
        assertEquals(1, r.record.released.get())
    }

    @Test
    fun `stop with nothing started releases an installed record once`() {
        val rec = FakeRecord(1, chunkBytes)
        val ended = AtomicInteger()
        val feed = TakeoverFeed(TakeoverTrace(), { ended.incrementAndGet() })
        assertTrue(feed.install(rec) { true })
        feed.stop(); feed.stop()
        assertEquals(1, rec.released.get()); assertEquals(1, ended.get())
    }

    @Test
    fun `the takeover_silent debug fault sends exact zeros whatever was read, so the both-sides gate has something to refuse`() {
        DebugFaults.readForTest = { "takeover_silent" }
        try {
            val r = Rig(FakeRecord(chunks = 3, chunkBytes = chunkBytes))
            r.begin(pcmStream(r.log), ctlStream(r.log))
            assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
            val bytes = r.log.pcm.toByteArray()
            assertEquals(3 * chunkBytes, bytes.size)
            assertTrue(bytes.all { it == 0.toByte() })
        } finally { DebugFaults.readForTest = null }
    }

    @Test
    fun `the takeover_feed_dies debug fault ends the read with an error after its delay`() {
        DebugFaults.readForTest = { "takeover_feed_dies=1" }
        try {
            val r = Rig(FakeRecord(chunks = 100_000, chunkBytes = chunkBytes))
            r.begin(pcmStream(r.log), ctlStream(r.log))
            assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
            assertEquals(1, r.record.released.get())
            assertTrue(r.trace.dump().contains("FEED_END"))
        } finally { DebugFaults.readForTest = null }
    }

    @Test
    fun `the four takeover faults parse, and a release build has none`() {
        val s = DebugFaults.parse("handoff_end_for_good=3000,takeover_proof_unproven,takeover_feed_dies=2000,takeover_silent", debug = true)
        assertEquals(3_000L, s.ms(DebugFaults.Fault.HANDOFF_END_FOR_GOOD))
        assertTrue(s.has(DebugFaults.Fault.TAKEOVER_PROOF_UNPROVEN) && s.has(DebugFaults.Fault.TAKEOVER_SILENT))
        assertEquals(2_000L, s.ms(DebugFaults.Fault.TAKEOVER_FEED_DIES))
        assertTrue(DebugFaults.parse("handoff_end_for_good,takeover_silent", debug = false).faults.isEmpty())
    }
}
