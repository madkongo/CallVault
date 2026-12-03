package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.TakeoverCtl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 slice (c): the app's relay, run on the calling thread with in-memory pipes. */
class TakeoverStreamRelayTest {
    private val rate = 48_000
    private fun first(ch: Int = 1, r: Int = rate) = TakeoverCtl.Event.First(1_000L, true, r, ch)

    private class Hooks(val firstGapFrames: Long = 0L) : TakeoverStreamRelay.Hooks {
        lateinit var relay: TakeoverStreamRelay
        var first: TakeoverCtl.Event.First? = null
        val gaps = ArrayList<Pair<Long, Long>>()
        val events = ArrayList<Pair<TakeoverCtl.Event, Long>>()
        val gate = ArrayList<GateVerdict>()
        var end: RelayEnd? = null
        var streamFrames = -1L
        override fun onFirst(first: TakeoverCtl.Event.First) { this.first = first; relay.go(firstGapFrames) }
        override fun markGapAtStream(streamOutFrame: Long, frames: Long) { gaps += streamOutFrame to frames }
        override fun onGate(verdict: GateVerdict, gate: BothSidesGate) { this.gate += verdict }
        override fun onStreamEvent(event: TakeoverCtl.Event, atOutFrame: Long) { events += event to atOutFrame }
        override fun onEnd(end: RelayEnd, streamFrames: Long) { this.end = end; this.streamFrames = streamFrames }
    }

    private fun run(
        ctl: List<ByteArray>, pcm: ByteArray, hooks: Hooks = Hooks(), targetCh: Int = 1, targetRate: Int = rate, sink: RecordingSink = RecordingSink(),
        reference: CaptureShape = CaptureShape.MIXED,
    ): Pair<Hooks, RecordingSink> {
        val ctlIn = BlockingBytes(); ctl.forEach { ctlIn.push(it) }; ctlIn.eof()
        val pcmIn = BlockingBytes(); pcmIn.push(pcm); pcmIn.eof()
        val relay = TakeoverStreamRelay(pcmIn, ctlIn, sink, targetCh, targetRate, { ch, r -> BothSidesGate(ch, r, reference, { 0L }) }, { CountState.COUNT }, hooks)
        hooks.relay = relay
        relay.run()
        return hooks to sink
    }

    private fun e(x: TakeoverCtl.Event) = TakeoverCtl.encode(x)

    @Test(timeout = 30_000)
    fun `raw PCM passes byte-exact, no header byte reaches the recording, and a clean END is STOP`() {
        val pcm = patternMono(4_800)
        val (h, sink) = run(listOf(e(first()), e(TakeoverCtl.Event.End(4_800, TakeoverCtl.EndReason.STOP))), pcm)
        assertArrayEquals(pcm, sink.snapshot())
        assertEquals(RelayEnd.STOP, h.end); assertEquals(4_800L, h.streamFrames)
        assertTrue("the sink is closed once the relay is done", sink.closed)
    }

    @Test(timeout = 30_000)
    fun `the first gap is zero frames in the recording's shape, written before any PCM`() {
        val pcm = patternMono(1_000)
        val (_, sink) = run(listOf(e(first()), e(TakeoverCtl.Event.End(1_000, TakeoverCtl.EndReason.STOP))), pcm, Hooks(firstGapFrames = 480))
        val out = sink.snapshot()
        assertEquals(480 * 2 + pcm.size, out.size)
        assertTrue(out.take(960).all { it == 0.toByte() })
        assertArrayEquals(pcm, out.copyOfRange(960, out.size))
    }

    @Test(timeout = 30_000)
    fun `a GAP lands at its exact stream frame inside one read, zeros are written and the encoder is marked there`() {
        val pcm = patternMono(3_840)
        val gap = TakeoverCtl.Event.Gap(1_920, 480, TakeoverCtl.GapKind.OVERRUN)
        val (h, sink) = run(listOf(e(first()), e(gap), e(TakeoverCtl.Event.End(3_840, TakeoverCtl.EndReason.STOP))), pcm)
        val out = sink.snapshot()
        assertEquals((3_840 + 480) * 2, out.size)
        assertArrayEquals(pcm.copyOfRange(0, 1_920 * 2), out.copyOfRange(0, 1_920 * 2))
        assertTrue(out.copyOfRange(1_920 * 2, (1_920 + 480) * 2).all { it == 0.toByte() })
        assertArrayEquals(pcm.copyOfRange(1_920 * 2, pcm.size), out.copyOfRange((1_920 + 480) * 2, out.size))
        assertEquals(listOf(1_920L to 480L), h.gaps)
    }

    @Test(timeout = 30_000)
    fun `a gap in a faster recording rate is written in the recording's frames`() {
        val pcm = patternMono(1_600) // 16 kHz stream, 100 ms
        val gap = TakeoverCtl.Event.Gap(800, 160, TakeoverCtl.GapKind.DROP) // 10 ms at 16 kHz = 480 frames at 48 kHz
        val (h, _) = run(listOf(e(first(1, 16_000)), e(gap), e(TakeoverCtl.Event.End(1_600, TakeoverCtl.EndReason.STOP))), pcm, targetRate = 48_000)
        assertEquals(1, h.gaps.size)
        assertEquals(480L, h.gaps[0].second)
    }

    @Test(timeout = 30_000)
    fun `a malformed control record ends as CTL_INVALID`() {
        val bad = e(TakeoverCtl.Event.Restored(5)).also { it[3] = 9 }
        val (h, _) = run(listOf(e(first()), bad), patternMono(1_000))
        assertEquals(RelayEnd.CTL_INVALID, h.end)
    }

    @Test(timeout = 30_000)
    fun `an unfinished record at the end of the control pipe is CTL_INVALID`() {
        val (h, _) = run(listOf(e(first()), e(TakeoverCtl.Event.End(0, TakeoverCtl.EndReason.STOP)).copyOf(7)), patternMono(10))
        assertEquals(RelayEnd.CTL_INVALID, h.end)
    }

    @Test(timeout = 30_000)
    fun `a record split across two pieces is parsed once, whole (L1)`() {
        val g = e(TakeoverCtl.Event.Gap(100, 50, TakeoverCtl.GapKind.OVERRUN))
        val end = e(TakeoverCtl.Event.End(1_000, TakeoverCtl.EndReason.STOP))
        val (h, _) = run(listOf(e(first()), g.copyOfRange(0, 10), g.copyOfRange(10, 24), end), patternMono(1_000))
        assertEquals(listOf(100L to 50L), h.gaps)
        assertEquals(RelayEnd.STOP, h.end)
    }

    @Test(timeout = 30_000)
    fun `EOF with no END is the recorder gone, and each END reason maps to its end`() {
        assertEquals(RelayEnd.RECORDER_GONE, run(listOf(e(first())), patternMono(100)).first.end)
        assertEquals(RelayEnd.APP_GONE, run(listOf(e(first()), e(TakeoverCtl.Event.End(100, TakeoverCtl.EndReason.APP_GONE))), patternMono(100)).first.end)
        assertEquals(RelayEnd.READ_ERROR, run(listOf(e(first()), e(TakeoverCtl.Event.End(100, TakeoverCtl.EndReason.READ_ERROR))), patternMono(100)).first.end)
    }

    @Test(timeout = 30_000)
    fun `a stream that ends before FIRST is the recorder gone`() = assertEquals(RelayEnd.RECORDER_GONE, run(emptyList(), ByteArray(0)).first.end)

    @Test(timeout = 30_000)
    fun `a stereo stream is converted to a mono recording and the gate runs on the stream's own PCM`() {
        val frames = 4_800
        val st = ByteArray(frames * 4)
        for (i in 0 until frames) { val s = 4_000; st[4 * i] = s.toByte(); st[4 * i + 1] = (s shr 8).toByte(); st[4 * i + 2] = s.toByte(); st[4 * i + 3] = (s shr 8).toByte() }
        val (h, sink) = run(listOf(e(first(2)), e(TakeoverCtl.Event.End(frames.toLong(), TakeoverCtl.EndReason.STOP))), st, targetCh = 1)
        assertEquals(frames * 2, sink.snapshot().size)
        assertEquals(RelayEnd.STOP, h.end)
    }

    @Test(timeout = 30_000)
    fun `a sink that breaks ends as SINK_BROKEN`() {
        val sink = RecordingSink().apply { failWith = java.io.IOException("EPIPE") }
        val (h, _) = run(listOf(e(first()), e(TakeoverCtl.Event.End(1_000, TakeoverCtl.EndReason.STOP))), patternMono(1_000), sink = sink)
        assertEquals(RelayEnd.SINK_BROKEN, h.end)
    }

    @Test(timeout = 30_000)
    fun `a restore event is reported at its frame`() {
        val (h, _) = run(listOf(e(first()), e(TakeoverCtl.Event.Restored(500)), e(TakeoverCtl.Event.End(1_000, TakeoverCtl.EndReason.STOP))), patternMono(1_000))
        assertEquals(listOf(TakeoverCtl.Event.Restored(500) to 500L), h.events)
    }

    @Test(timeout = 30_000)
    fun `the gate's verdict reaches the hook once`() {
        val (h, _) = run(listOf(e(first()), e(TakeoverCtl.Event.End(144_000, TakeoverCtl.EndReason.STOP))), patternMono(144_000))
        assertEquals(1, h.gate.size)
        assertTrue(h.gate[0] is GateVerdict.Pass)
    }

    @Test(timeout = 30_000)
    fun `a relay that is cancelled while it waits for a read ends as CANCELLED and closes its inputs`() {
        val ctlIn = BlockingBytes(); ctlIn.push(e(first()))
        val pcmIn = BlockingBytes() // nothing will ever arrive
        val hooks = Hooks()
        val relay = TakeoverStreamRelay(pcmIn, ctlIn, RecordingSink(), 1, rate, { ch, r -> BothSidesGate(ch, r, CaptureShape.MIXED, { 0L }) }, { CountState.COUNT }, hooks)
        hooks.relay = relay
        relay.start()
        Thread.sleep(100)
        relay.cancel()
        assertTrue(relay.awaitDone(5_000))
        assertEquals(RelayEnd.CANCELLED, hooks.end)
    }

    @Test(timeout = 30_000)
    fun `a Swapped event writes its gap zeros and the mark at the exact frame with 64 KiB queued, and the far gate re-arms`() {
        // 64 KiB of PCM is already queued when the event is read: the event still lands at its own stream frame, never at the end of the read.
        val frames = 16_384
        val pcm = patternMono(frames)
        val swap = TakeoverCtl.Event.Swapped(8_000, 480, sink = true, farChannel = 0, carryHeard = false)
        val (h, sink) = run(listOf(e(first()), e(swap), e(TakeoverCtl.Event.End(frames.toLong(), TakeoverCtl.EndReason.STOP))), pcm)
        val out = sink.snapshot()
        assertEquals((frames + 480) * 2, out.size)
        assertArrayEquals(pcm.copyOfRange(0, 8_000 * 2), out.copyOfRange(0, 8_000 * 2))
        assertTrue(out.copyOfRange(8_000 * 2, (8_000 + 480) * 2).all { it == 0.toByte() })
        assertArrayEquals(pcm.copyOfRange(8_000 * 2, pcm.size), out.copyOfRange((8_000 + 480) * 2, out.size))
        assertEquals(listOf(8_000L to 480L), h.gaps)
        assertTrue(h.events.any { it.first == swap })
    }

    @Test(timeout = 30_000)
    fun `a Swapped event with no gap writes no zeros and no mark`() {
        val pcm = patternMono(4_000)
        val swap = TakeoverCtl.Event.Swapped(2_000, 0, sink = false, farChannel = 1, carryHeard = true)
        val (h, sink) = run(listOf(e(first()), e(swap), e(TakeoverCtl.Event.End(4_000, TakeoverCtl.EndReason.STOP))), pcm)
        assertArrayEquals(pcm, sink.snapshot())
        assertTrue(h.gaps.isEmpty())
    }
}
