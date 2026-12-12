/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D3 round 3 (BabApps #393): the composite driven by the REAL [TakeoverFeed] (its two threads, its queue and control events) with the real
 * [CallComposite], [CompositeDriver] and privacy hold. Time is virtual: the scripted record advances it by 40 ms per read and plays the sink reader's part (slots and
 * player reads) at that time, so the pairing is exact and nothing here depends on the wall clock. Tagged samples: near 100, VOICE_CALL far 200, carrier sink 7, another
 * app's audio 666.
 */
class TakeoverFeedCompositeTest {
    private val rate = 16_000
    private val carrier = CarrierUidSet.build(1000, 1001, null, emptySet())
    private val slotFrames = rate * 20 / 1000

    private class Host : SinkHost {
        val closes = java.util.concurrent.atomic.AtomicInteger()
        var finalPolls = 0
        var finalUids: List<Int>? = listOf(1000)
        override fun open(composite: CallComposite) = SwitchCode.OK
        override fun close() { closes.incrementAndGet() }
        override fun finalPoll(composite: CallComposite) { finalPolls++; composite.onPlayerPoll(Long.MAX_VALUE / 4, finalUids) }
    }

    /** Stereo VOICE_CALL, 40 ms per read; [onRead] plays the sink reader at the virtual time of the chunk's end. */
    private inner class ScriptedRecord(val clock: AtomicLong, val chunks: Int, val onRead: (chunk: Int, startMs: Long) -> Unit) : TakeoverRecord {
        override val audioSessionId = 5
        override val bufferSizeInFrames = 19_200
        private var n = 0
        @Volatile var gone = false
        override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
            if (gone || n >= chunks) return -1
            val startMs = clock.get()
            clock.addAndGet(40)
            val frames = rate * 40 / 1000
            for (f in 0 until frames) {
                put(buffer, offset + f * 4, 100); put(buffer, offset + f * 4 + 2, 200)
            }
            onRead(n, startMs)
            n++
            return frames * 4
        }
        private fun put(b: ByteArray, at: Int, v: Int) { b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte() }
        override fun timestamp(): TakeoverTimestamp? = null
        override fun stop() {}
        override fun release() { gone = true }
    }

    private class Out {
        val pcm = ByteArrayOutputStream(); val ctl = ByteArrayOutputStream()
        val closed = CountDownLatch(2)
        fun stream(into: ByteArrayOutputStream) = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) { synchronized(into) { into.write(b, off, len) } }
            override fun close() { closed.countDown() }
        }
        fun samples(): List<Short> = synchronized(pcm) { pcm.toByteArray().let { b -> List(b.size / 2) { ((b[2 * it].toInt() and 0xFF) or (b[2 * it + 1].toInt() shl 8)).toShort() } } }
        fun events(): List<TakeoverCtl.Event> = synchronized(ctl) { ctl.toByteArray().let { TakeoverCtl.Decoder().feed(it, it.size) } }
    }

    private class Run(val feed: TakeoverFeed, val out: Out, val composite: CallComposite, val host: Host)

    /** A K1 composite (far = SINK from the first frame) run through the real feed to the end of the scripted record. */
    private fun k1(chunks: Int, sinkTag: (chunk: Int) -> Short = { 7 }, uids: (chunk: Int) -> List<Int>? = { listOf(1000) }, stallAtChunk: Pair<Int, Long>? = null): Run {
        val clock = AtomicLong(1_000)
        val host = Host()
        val composite = CallComposite(rate, 0, { clock.get() }, host, initialFar = FarSrc.SINK)
        assertEquals(SwitchCode.OK, composite.openCandidate(carrier, 1))
        assertEquals(SwitchCode.OK, composite.select(FarSrc.SINK, 1))
        val holder = CompositeHolder()
        val feed = TakeoverFeed(TakeoverTrace(), onEnded = {}, boottimeNanos = { clock.get() * 1_000_000L }, holder = holder, nanoClock = { clock.get() * 1_000_000L })
        val record = ScriptedRecord(clock, chunks) { chunk, startMs ->
            // The record's read took [stallAtChunk].second ms longer than the audio it returned: the ring overran while the reader was away.
            if (stallAtChunk != null && chunk == stallAtChunk.first) clock.addAndGet(stallAtChunk.second)
            // The sink reader's part: the two 20 ms slots of this chunk, then a player read that BEGINS at the chunk's end.
            for (k in 0 until 2) composite.pushSink(startMs + k * 20, ShortArray(slotFrames) { sinkTag(chunk) })
            composite.onPlayerPoll(startMs + 40, uids(chunk))
        }
        val out = Out()
        assertTrue(feed.install(record) { true })
        feed.startStreams(record, rate, 2, out.stream(out.pcm), out.stream(out.ctl), composite)
        assertTrue("both ends closed", out.closed.await(20, TimeUnit.SECONDS))
        return Run(feed, out, composite, host)
    }

    private fun Out.near() = samples().filterIndexed { i, _ -> i % 2 == 0 }
    private fun Out.far() = samples().filterIndexed { i, _ -> i % 2 == 1 }

    @Test(timeout = 60_000)
    fun `K1 - the stream is the whole call, near untouched, far from the sink from the first frame, with no swap event`() {
        val r = k1(chunks = 60)
        assertEquals("every captured frame is in the stream, the held tail included", 60 * (rate * 40 / 1000), r.out.near().size)
        assertEquals(setOf<Short>(100), r.out.near().toSet())
        assertEquals("the far channel is the sink's, verified, from the first frame to the last", setOf<Short>(7), r.out.far().toSet())
        assertTrue("FIRST came first", r.out.events().first() is TakeoverCtl.Event.First)
        assertTrue("no change of source was announced: the stream began on the sink", r.out.events().none { it is TakeoverCtl.Event.Swapped })
        assertEquals("one last bounded player read at the end", 1, r.host.finalPolls)
        assertTrue("the sink is closed with the stream", r.host.closes.get() >= 1)
    }

    @Test(timeout = 60_000)
    fun `privacy - another app's audio never reaches the stream, and the far side falls back to VOICE_CALL with a Swapped event`() {
        // From chunk 30 another app plays call audio (666) and the player list says so; the sink carried it from that chunk on.
        val r = k1(chunks = 60, sinkTag = { c -> if (c >= 30) 666 else 7 }, uids = { c -> if (c >= 30) listOf(1000, 10234) else listOf(1000) })
        val far = r.out.far()
        assertFalse("not one sample of the other app", far.contains(666))
        assertEquals("the call's length is whole", 60 * (rate * 40 / 1000), far.size)
        assertTrue("the far side is the carrier's sink, then VOICE_CALL's own far side", far.first() == 7.toShort() && far.last() == 200.toShort())
        val swaps = r.out.events().filterIsInstance<TakeoverCtl.Event.Swapped>()
        assertEquals(1, swaps.size)
        assertFalse("back to VOICE_CALL: sink=false", swaps[0].sink)
        assertEquals("the far channel is the one that is not the user's", 1, swaps[0].farChannel)
        assertEquals("the host was told to close the sink", true, r.host.closes.get() >= 1)
    }

    @Test(timeout = 60_000)
    fun `an unreadable player list is a foreign player - the held window is zeros, never raw`() {
        val r = k1(chunks = 40, sinkTag = { 666 }, uids = { null })
        assertFalse(r.out.far().contains(666))
        assertTrue("a window of zeros then VOICE_CALL's far", r.out.far().contains(0) && r.out.far().last() == 200.toShort())
    }

    @Test(timeout = 60_000)
    fun `a ring overrun measured by the reader becomes a Gap event at the place it happened in the composite's timeline`() {
        val clock = AtomicLong(1_000)
        val composite = CallComposite(rate, 0, { clock.get() }, Host(), initialFar = FarSrc.VC_FAR)
        val driver = CompositeDriver(composite, rate) { clock.get() * 1_000_000L }
        // The driver on its own: a gap pushed between two chunks leaves in order between their slots.
        val chunk = ByteArray(rate * 40 / 1000 * 4)
        driver.push(chunk, chunk.size, 1_040_000_000L)
        driver.gap(320)
        driver.push(chunk, chunk.size, 1_120_000_000L)
        clock.set(5_000)
        val parts = driver.finish()
        val gapAt = parts.indexOfFirst { it is DrivenPart.Gap }
        assertTrue(gapAt > 0)
        assertEquals(320L, (parts[gapAt] as DrivenPart.Gap).frames)
        assertTrue("PCM on both sides of it", parts.take(gapAt).any { it is DrivenPart.Pcm } && parts.drop(gapAt + 1).any { it is DrivenPart.Pcm })
    }

    @Test(timeout = 60_000)
    fun `an overrun gap hands the output the composite has ready at that moment to the stream, not to the floor (BabApps 569 round 2)`() {
        val chunks = 60
        val run = k1(chunks, stallAtChunk = 30 to 3_000L)

        val gaps = run.out.events().filterIsInstance<TakeoverCtl.Event.Gap>().filter { it.kind == TakeoverCtl.GapKind.OVERRUN }
        assertTrue("an overrun Gap event reaches the stream: ${run.out.events()}", gaps.isNotEmpty())
        assertEquals("every frame the record gave still leaves the feed: near ${run.out.near().size}", chunks * rate * 40 / 1000, run.out.near().size)
    }
}
