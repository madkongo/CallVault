package com.baba.callvault.services.recording.handoff

import android.os.ParcelFileDescriptor
import com.baba.callvault.server.TakeoverCode
import com.baba.callvault.server.TakeoverCtl
import com.baba.callvault.server.TakeoverReply
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 slice (d): the drain thread's continuation, with fake ports and the real relay and gate. */
class TakeoverSegmentTest {
    private val rate = 48_000

    private class Ports(val replyText: String?, val reference: CaptureShape = CaptureShape.MIXED) : TakeoverSegment.Ports {
        val ctl = BlockingBytes(); val pcm = BlockingBytes(); val sink = RecordingSink()
        val pipes = TakeoverSegment.Pipes(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        val stops = AtomicInteger(); val asks = AtomicInteger(); val tails = ArrayList<Long>(); val resumed = ArrayList<Long>(); val gapNext = ArrayList<Long>()
        val midGaps = ArrayList<Pair<Long, Long>>(); val gates = ArrayList<GateVerdict>(); var cancelRegistered = 0; var cancelCleared = 0
        @Volatile var audioEndNs = 0L; @Volatile var nowNs = 1_000_000_000L
        var pipesOk = true
        override fun createPipes() = if (pipesOk) pipes else null
        override fun ask(pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor): String? { asks.incrementAndGet(); return replyText }
        override fun stopRecorder() { stops.incrementAndGet() }
        override fun newRelay(pcmIn: ParcelFileDescriptor, ctlIn: ParcelFileDescriptor, shape: TakeoverReply, hooks: TakeoverSegment.RelayHooks) =
            TakeoverStreamRelay(pcm, ctl, sink, 1, 48_000, { ch, r -> BothSidesGate(ch, r, reference, System::currentTimeMillis) }, { CountState.COUNT }, hooks)
        override fun markGapNext(frames: Long) { gapNext += frames }
        override fun markGapAtStream(streamOutFrame: Long, frames: Long) { midGaps += streamOutFrame to frames }
        override fun streamEvent(event: TakeoverCtl.Event, atOutFrame: Long) {}
        override fun gateVerdict(verdict: GateVerdict, measured: CaptureShape, identicalPercent: Int, countedMs: Long) { gates += verdict }
        override fun boottimeNowNs() = nowNs
        override fun audioEndBoottimeNs() = audioEndNs
        override fun targetRate() = 48_000
        override fun registerCancel(cancel: (() -> Unit)?) { if (cancel != null) cancelRegistered++ else cancelCleared++ }
        override fun addTail(ms: Long) { tails += ms }
        override fun resumed(gapMs: Long) { resumed += gapMs }
        override fun log(event: String) {}
    }

    private fun taken(ch: Int = 1) = TakeoverReply(TakeoverCode.TAKEN, rate, ch).encode()
    private fun first(boottimeNs: Long = 1_500_000_000L) = TakeoverCtl.Event.First(boottimeNs, true, rate, 1)

    private fun segment(p: Ports, signal: TakeoverSignal = TakeoverSignal(), firstMs: Long = 400, eofMs: Long = 300, gateMs: Long = 5_000) =
        TakeoverSegment(p, signal, firstMs, eofMs, gateMs) to signal

    @Test
    fun `a refusal closes the read ends, never stops the recorder and gives today's tail`() {
        val p = Ports(TakeoverReply.refused(TakeoverCode.REFUSED_NOT_OPEN).encode())
        val r = segment(p).first.run()
        assertTrue(r is TakeoverResult.Refused && r.reply?.code == TakeoverCode.REFUSED_NOT_OPEN)
        assertEquals(0, p.stops.get())
        verify { p.pipes.pcmRead.close() }; verify { p.pipes.ctlRead.close() }
        verify { p.pipes.pcmWrite.close() }; verify { p.pipes.ctlWrite.close() }
    }

    @Test
    fun `the pipes that cannot be made are a refusal and nothing is asked`() {
        val p = Ports(taken()); p.pipesOk = false
        assertTrue(segment(p).first.run() is TakeoverResult.Refused)
        assertEquals(0, p.asks.get())
    }

    @Test
    fun `no answer, or an answer that does not parse, is UNKNOWN - the recorder is told to stop and the pipes close`() {
        for (reply in listOf(null, "garbage", "v1;TAKEN;rate=0;ch=2")) {
            val p = Ports(reply)
            val r = segment(p).first.run()
            assertTrue("$reply", r is TakeoverResult.Unknown)
            assertEquals("$reply", 1, p.stops.get())
            verify { p.pipes.pcmRead.close() }
        }
    }

    @Test
    fun `no FIRST within its bound stops the recorder and cancels the relay`() {
        val p = Ports(taken())
        val r = segment(p, firstMs = 150).first.run()
        assertEquals(TakeoverResult.FirstMissing(late = true), r)
        assertEquals(1, p.stops.get())
        assertEquals(1, p.cancelRegistered); assertEquals(1, p.cancelCleared)
    }

    @Test
    fun `a stop signalled before FIRST ends normally, stopping the recorder`() {
        val p = Ports(taken())
        val (seg, signal) = segment(p, firstMs = 5_000)
        signal.set(TakeoverSignal.STOP)
        p.ctl.eof(); p.pcm.eof()
        val r = seg.run()
        assertTrue(r is TakeoverResult.Stopped && !r.resumed)
        assertEquals(1, p.stops.get())
    }

    @Test
    fun `TAKEN with one channel is accepted and streamed, and a passing gate claims resumed with the measured gap`() {
        val p = Ports(taken(ch = 1)); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(first(boottimeNs = 1_500_000_000L)) // 500 ms after part 1's last audio
        p.pcm.push(patternMono(144_000)) // 3 s of sound: the gate (reference MIXED) passes
        Thread { Thread.sleep(400); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(144_000, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertEquals(listOf(24_000L), p.gapNext) // 500 ms at 48 kHz, asked of the encoder BEFORE its zeros were written
        assertEquals(listOf(500L), p.resumed)
        assertTrue(r is TakeoverResult.Stopped && r.resumed)
        assertEquals("zeros first, then the PCM", 24_000 * 2 + 144_000 * 2, p.sink.snapshot().size)
        assertEquals(1, p.stops.get())
        assertEquals(1, p.cancelRegistered); assertEquals(1, p.cancelCleared)
    }

    @Test
    fun `nothing is claimed before the gate - a stream of exact zeros fails it, stops the recorder and cancels the relay`() {
        val p = Ports(taken())
        val (seg, _) = segment(p)
        p.ctl.push(first())
        p.pcm.push(ByteArray(144_000 * 2))
        val r = seg.run()
        assertTrue(r is TakeoverResult.GateFailed && r.fail == GateFail.SIDES_ZERO)
        assertTrue("never said resumed", p.resumed.isEmpty())
        assertEquals(1, p.stops.get())
    }

    @Test
    fun `a stream that ends without a stop is a loud early end with its reason`() {
        for ((end, expected) in listOf(TakeoverCtl.EndReason.APP_GONE to RelayEnd.APP_GONE, TakeoverCtl.EndReason.READ_ERROR to RelayEnd.READ_ERROR)) {
            val p = Ports(taken())
            val (seg, _) = segment(p)
            p.ctl.push(first()); p.pcm.push(patternMono(4_800)); p.pcm.eof()
            p.ctl.push(TakeoverCtl.Event.End(4_800, end)); p.ctl.eof()
            val r = seg.run()
            assertTrue("$end: $r", r is TakeoverResult.Ended && r.end == expected && !r.resumed)
            assertEquals(1, p.stops.get())
        }
    }

    @Test
    fun `EOF with no END is the recorder gone`() {
        val p = Ports(taken()); val (seg, _) = segment(p)
        p.ctl.push(first()); p.pcm.push(patternMono(100)); p.pcm.eof(); p.ctl.eof()
        val r = seg.run()
        assertTrue(r is TakeoverResult.Ended && r.end == RelayEnd.RECORDER_GONE)
    }

    @Test
    fun `a relay that does not finish within the EOF bound after a stop is cancelled and the tail is counted`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p, eofMs = 200)
        p.ctl.push(first()); p.pcm.push(patternMono(144_000)) // the recorder never closes its pipes
        Thread { Thread.sleep(300); signal.set(TakeoverSignal.STOP) }.start()
        val r = seg.run()
        assertTrue(r is TakeoverResult.Stopped && r.tailBounded)
        assertEquals(listOf(200L), p.tails)
    }

    @Test
    fun `an unmeasured first frame uses the app's own upper bound for the gap, never a guess below it`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L; p.nowNs = 3_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(TakeoverCtl.Event.First(1_000L, false, rate, 1)); p.pcm.push(patternMono(144_000))
        Thread { Thread.sleep(400); signal.set(TakeoverSignal.STOP); p.pcm.eof(); p.ctl.eof() }.start()
        seg.run()
        assertEquals(listOf(96_000L), p.gapNext) // now - audioEnd = 2 s
    }
}
