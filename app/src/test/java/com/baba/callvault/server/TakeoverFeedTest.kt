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
    private class FakeRecord(private val chunks: Int, private val chunkBytes: Int, private val then: Int = -1, private val gate: CountDownLatch? = null, private val ts: TakeoverTimestamp? = null) : TakeoverRecord {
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
        override fun timestamp(): TakeoverTimestamp? = ts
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

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
    fun `EPIPE on the PCM pipe ends it as APP_GONE, releases the record and frees the recorder`() {
        val r = Rig(FakeRecord(chunks = 20_000_000, chunkBytes = chunkBytes))
        r.begin(pcmStream(r.log, failAfterBytes = 2 * chunkBytes), ctlStream(r.log))
        assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
        assertTrue(r.trace.dump().contains("FEED_END;APP_GONE"))
        assertEquals(1, r.record.released.get())
    }

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
    fun `a read that keeps returning nothing ends as a read error instead of spinning`() {
        val r = Rig(FakeRecord(chunks = 0, chunkBytes = chunkBytes, then = 0))
        r.begin(pcmStream(r.log), ctlStream(r.log))
        assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
        assertEquals(1, r.record.released.get())
    }

    @Test(timeout = 30_000)
    fun `stop with nothing started releases an installed record once`() {
        val rec = FakeRecord(1, chunkBytes)
        val ended = AtomicInteger()
        val feed = TakeoverFeed(TakeoverTrace(), { ended.incrementAndGet() })
        assertTrue(feed.install(rec) { true })
        feed.stop(); feed.stop()
        assertEquals(1, rec.released.get()); assertEquals(1, ended.get())
    }

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
    fun `the four takeover faults parse, and a release build has none`() {
        val s = DebugFaults.parse("handoff_end_for_good=3000,takeover_proof_unproven,takeover_feed_dies=2000,takeover_silent", debug = true)
        assertEquals(3_000L, s.ms(DebugFaults.Fault.HANDOFF_END_FOR_GOOD))
        assertTrue(s.has(DebugFaults.Fault.TAKEOVER_PROOF_UNPROVEN) && s.has(DebugFaults.Fault.TAKEOVER_SILENT))
        assertEquals(2_000L, s.ms(DebugFaults.Fault.TAKEOVER_FEED_DIES))
        assertTrue(DebugFaults.parse("handoff_end_for_good,takeover_silent", debug = false).faults.isEmpty())
    }

    // ---- round 2 (M5 and Kotlin M1) ----

    @Test(timeout = 30_000)
    fun `a finished run's late end never releases the next takeover's record`() {
        val endedCount = AtomicInteger()
        val feed = TakeoverFeed(TakeoverTrace(), { endedCount.incrementAndGet() }, boottimeNanos = { 1_000_000_000L })
        val logA = Log(); val blockA = CountDownLatch(1)
        val recA = FakeRecord(chunks = 2, chunkBytes = chunkBytes, then = -1)
        assertTrue(feed.install(recA) { true })
        feed.startStreams(recA, rate, 1, pcmStream(logA, block = blockA), ctlStream(logA))
        // A's reader ends (its record is released and its slot emptied) while its writer is still stuck on a pipe the app is slow to drain.
        assertTrue("A's record released", (0 until 400).any { if (recA.released.get() == 1) true else { Thread.sleep(25); false } })
        // The next call's takeover installs and starts its own record in the same feed.
        val logB = Log(); val gateB = CountDownLatch(1)
        val recB = FakeRecord(chunks = 0, chunkBytes = chunkBytes, gate = gateB)
        assertTrue(feed.install(recB) { true })
        feed.startStreams(recB, rate, 1, pcmStream(logB), ctlStream(logB))
        blockA.countDown() // A's writer finishes now and runs its own end
        assertTrue("A's writer closed", (0 until 400).any { if (logA.pcmClosed && logA.ctlClosed) true else { Thread.sleep(25); false } })
        assertEquals("B's record was not touched by A's end", 0, recB.released.get())
        assertEquals("only A's own end was reported so far", 1, endedCount.get())
        feed.stop() // B's own stop releases B exactly once
        assertEquals(1, recB.released.get())
        assertEquals(2, endedCount.get())
    }

    @Test(timeout = 30_000)
    fun `a stop between install and start releases the installed record and a stale run is not ended in its place`() {
        val endedCount = AtomicInteger()
        val feed = TakeoverFeed(TakeoverTrace(), { endedCount.incrementAndGet() }, boottimeNanos = { 1_000_000_000L })
        val logA = Log()
        val recA = FakeRecord(chunks = 1, chunkBytes = chunkBytes, then = -1)
        assertTrue(feed.install(recA) { true })
        feed.startStreams(recA, rate, 1, pcmStream(logA), ctlStream(logA))
        assertTrue((0 until 400).any { if (logA.pcmClosed && logA.ctlClosed) true else { Thread.sleep(25); false } })
        val recB = FakeRecord(chunks = 0, chunkBytes = chunkBytes, gate = CountDownLatch(1))
        assertTrue(feed.install(recB) { true }) // installed, its threads not started yet
        feed.stop() // the stop lands in that window: it must release B, once, not "end" A's finished run
        assertEquals(1, recB.released.get())
        assertEquals(1, recA.released.get())
    }

    // ---- round 2 (M2 FIRST, M4 order, Error from Thread.start) ----

    private fun firstOf(ts: TakeoverTimestamp?): TakeoverCtl.Event.First {
        val r = Rig(FakeRecord(chunks = 2, chunkBytes = chunkBytes, ts = ts))
        r.begin(pcmStream(r.log), ctlStream(r.log))
        assertTrue(r.ended.await(10, TimeUnit.SECONDS)); r.awaitClosed()
        return events(r.log).filterIsInstance<TakeoverCtl.Event.First>().single()
    }

    @Test(timeout = 30_000)
    fun `M2 - a plausible server position is a measurement, a negative or impossible one or a far-off clock is not`() {
        // the Rig's boottime is 1_000_000_000 ns; one chunk is 1920 frames and the ring 19200
        val good = firstOf(TakeoverTimestamp(1_920L, 1_000_000_000L))
        assertTrue(good.measured)
        assertEquals(1_000_000_000L - 1_920L * (1_000_000_000L / rate), good.boottimeNs)
        assertTrue("negative (measured on the OP9)", !firstOf(TakeoverTimestamp(-300L, 1_000_000_000L)).measured)
        assertTrue("more than was read plus the ring", !firstOf(TakeoverTimestamp(1_920L + 19_200L + 1L, 1_000_000_000L)).measured)
        assertTrue("a clock reading 10 s from now", !firstOf(TakeoverTimestamp(1_920L, 11_000_000_000L)).measured)
        assertTrue("none at all", !firstOf(null).measured)
    }

    @Test(timeout = 30_000)
    fun `M4 - the FEED_END trace line is written before the pipes close, so the app's read cannot miss it`() {
        val trace = TakeoverTrace()
        val seenAtClose = java.util.concurrent.atomic.AtomicReference<String>()
        val log = Log()
        val ctl = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) { synchronized(log) { log.ctl.write(b, off, len) } }
            override fun close() { seenAtClose.compareAndSet(null, trace.dump()); log.ctlClosed = true }
        }
        val ended = CountDownLatch(1)
        val feed = TakeoverFeed(trace, { ended.countDown() }, boottimeNanos = { 1_000_000_000L })
        val rec = FakeRecord(chunks = 2, chunkBytes = chunkBytes)
        assertTrue(feed.install(rec) { true })
        feed.startStreams(rec, rate, 1, pcmStream(log), ctl)
        assertTrue(ended.await(10, TimeUnit.SECONDS)); assertTrue((0 until 200).any { if (log.ctlClosed) true else { Thread.sleep(25); false } })
        assertTrue("seen at close: ${seenAtClose.get()}", seenAtClose.get().contains("FEED_END"))
    }

    @Test(timeout = 30_000)
    fun `an Error from a thread start releases the record once, closes both streams and is rethrown to the caller`() {
        val endedCount = AtomicInteger()
        val feed = TakeoverFeed(TakeoverTrace(), { endedCount.incrementAndGet() }, boottimeNanos = { 1_000_000_000L })
        val log = Log()
        val rec = FakeRecord(chunks = 1, chunkBytes = chunkBytes)
        assertTrue(feed.install(rec) { true })
        TakeoverFeed.threadStartFault = { throw OutOfMemoryError("no thread") }
        try {
            val thrown = runCatching { feed.startStreams(rec, rate, 1, pcmStream(log), ctlStream(log)) }.exceptionOrNull()
            assertTrue("the Error reaches the caller, which answers ERROR: $thrown", thrown is OutOfMemoryError)
        } finally { TakeoverFeed.threadStartFault = null }
        assertEquals(1, rec.released.get()); assertEquals(1, endedCount.get())
        assertTrue(log.pcmClosed && log.ctlClosed)
    }
}
