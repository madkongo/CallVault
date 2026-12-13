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

    /** Waits (bounded) for the claim `resumed` the test asserts, then returns: a fixed sleep stops the call before a slow runner's gate has passed. On timeout it returns anyway, so the test fails on its assertion instead of hanging. */
    private fun awaitResumed(p: Ports, timeoutMs: Long = 10_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (synchronized(p.resumed) { p.resumed.isEmpty() } && System.nanoTime() < deadline) Thread.sleep(10)
    }

    private class Ports(val replyText: String?, val reference: CaptureShape = CaptureShape.MIXED, val reroute: () -> CaptureShape? = { null }, val count: () -> CountState = { CountState.COUNT }) : TakeoverSegment.Ports {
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
            TakeoverStreamRelay(pcm, ctl, sink, 1, 48_000, { ch, r -> BothSidesGate(ch, r, reference, System::currentTimeMillis, { _, _ -> }, reroute) }, count, hooks)
        override fun markGapNext(frames: Long) { gapNext += frames }
        override fun markGapAtStream(streamOutFrame: Long, frames: Long) { midGaps += streamOutFrame to frames }
        val resumedProven = ArrayList<Boolean>(); val streamGaps = ArrayList<Pair<TakeoverCtl.GapKind, Long>>(); var restores = 0; val firsts = ArrayList<FirstGap.Result>()
        override fun streamGap(kind: TakeoverCtl.GapKind, ms: Long) { streamGaps += kind to ms }
        override fun streamRestored() { restores++ }
        override fun firstFrame(gap: FirstGap.Result) { firsts += gap }
        override fun gateVerdict(verdict: GateVerdict, measured: CaptureShape, identicalPercent: Int, countedMs: Long) { gates += verdict }
        override fun boottimeNowNs() = nowNs
        override fun audioEndBoottimeNs() = audioEndNs
        override fun targetRate() = 48_000
        override fun registerCancel(cancel: (() -> Unit)?) { if (cancel != null) cancelRegistered++ else cancelCleared++ }
        override fun addTail(ms: Long) { tails += ms }
        override fun resumed(gapMs: Long, shapeProven: Boolean) { resumed += gapMs; resumedProven += shapeProven }
        override fun log(event: String) {}
    }

    private fun taken(ch: Int = 1) = TakeoverReply(TakeoverCode.TAKEN, rate, ch).encode()
    private fun first(boottimeNs: Long = 1_500_000_000L) = TakeoverCtl.Event.First(boottimeNs, true, rate, 1)

    private fun segment(p: Ports, signal: TakeoverSignal = TakeoverSignal(), firstMs: Long = 400, eofMs: Long = 300, gateMs: Long = 5_000) =
        TakeoverSegment(p, signal, firstMs, eofMs, gateMs) to signal

    @Test(timeout = 30_000)
    fun `a refusal closes the read ends, never stops the recorder and gives today's tail`() {
        val p = Ports(TakeoverReply.refused(TakeoverCode.REFUSED_NOT_OPEN).encode())
        val r = segment(p).first.run()
        assertTrue(r is TakeoverResult.Refused && r.reply?.code == TakeoverCode.REFUSED_NOT_OPEN)
        assertEquals(0, p.stops.get())
        verify { p.pipes.pcmRead.close() }; verify { p.pipes.ctlRead.close() }
        verify { p.pipes.pcmWrite.close() }; verify { p.pipes.ctlWrite.close() }
    }

    @Test(timeout = 30_000)
    fun `the pipes that cannot be made are a refusal and nothing is asked`() {
        val p = Ports(taken()); p.pipesOk = false
        assertTrue(segment(p).first.run() is TakeoverResult.Refused)
        assertEquals(0, p.asks.get())
    }

    @Test(timeout = 30_000)
    fun `no answer, or an answer that does not parse, is UNKNOWN - the recorder is told to stop and the pipes close`() {
        for (reply in listOf(null, "garbage", "v1;TAKEN;rate=0;ch=2")) {
            val p = Ports(reply)
            val r = segment(p).first.run()
            assertTrue("$reply", r is TakeoverResult.Unknown)
            assertEquals("$reply", 1, p.stops.get())
            verify { p.pipes.pcmRead.close() }
        }
    }

    @Test(timeout = 30_000)
    fun `no FIRST within its bound stops the recorder and cancels the relay`() {
        val p = Ports(taken())
        val r = segment(p, firstMs = 150).first.run()
        assertEquals(TakeoverResult.FirstMissing(late = true), r)
        assertEquals(1, p.stops.get())
        assertEquals(1, p.cancelRegistered); assertEquals(1, p.cancelCleared)
    }

    @Test(timeout = 30_000)
    fun `a stop signalled before FIRST ends normally, stopping the recorder`() {
        val p = Ports(taken())
        val (seg, signal) = segment(p, firstMs = 5_000)
        signal.set(TakeoverSignal.STOP)
        p.ctl.eof(); p.pcm.eof()
        val r = seg.run()
        assertTrue(r is TakeoverResult.Stopped && !r.resumed)
        assertEquals(1, p.stops.get())
    }

    @Test(timeout = 30_000)
    fun `TAKEN with one channel is accepted and streamed, and a passing gate claims resumed with the measured gap`() {
        val p = Ports(taken(ch = 1)); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(first(boottimeNs = 1_500_000_000L)) // 500 ms after part 1's last audio
        p.pcm.push(patternMono(144_000)) // 3 s of sound: the gate (reference MIXED) passes
        Thread { awaitResumed(p); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(144_000, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertEquals(listOf(24_000L), p.gapNext) // 500 ms at 48 kHz, asked of the encoder BEFORE its zeros were written
        assertEquals(listOf(500L), p.resumed)
        assertTrue(r is TakeoverResult.Stopped && r.resumed)
        assertEquals("zeros first, then the PCM", 24_000 * 2 + 144_000 * 2, p.sink.snapshot().size)
        assertEquals(1, p.stops.get())
        assertEquals(1, p.cancelRegistered); assertEquals(1, p.cancelCleared)
    }

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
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

    @Test(timeout = 30_000)
    fun `EOF with no END is the recorder gone`() {
        val p = Ports(taken()); val (seg, _) = segment(p)
        p.ctl.push(first()); p.pcm.push(patternMono(100)); p.pcm.eof(); p.ctl.eof()
        val r = seg.run()
        assertTrue(r is TakeoverResult.Ended && r.end == RelayEnd.RECORDER_GONE)
    }

    @Test(timeout = 30_000)
    fun `a relay that does not finish within the EOF bound after a stop is cancelled and the tail is counted`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p, eofMs = 200)
        p.ctl.push(first()); p.pcm.push(patternMono(144_000)) // the recorder never closes its pipes
        Thread { Thread.sleep(300); signal.set(TakeoverSignal.STOP) }.start()
        val r = seg.run()
        assertTrue(r is TakeoverResult.Stopped && r.tailBounded)
        assertEquals(listOf(200L), p.tails)
    }

    @Test(timeout = 30_000)
    fun `an unmeasured first frame uses the app's own upper bound for the gap, never a guess below it`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L; p.nowNs = 3_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(TakeoverCtl.Event.First(1_000L, false, rate, 1)); p.pcm.push(patternMono(144_000))
        Thread { Thread.sleep(400); signal.set(TakeoverSignal.STOP); p.pcm.eof(); p.ctl.eof() }.start()
        seg.run()
        assertEquals(listOf(96_000L), p.gapNext) // now - audioEnd = 2 s
    }

    // ---- round 2 (H1): a gate that fails after a re-arm ends the recording loudly ----

    /** [zeroFrames] defaults to a bit over the counted cap (20 s): a side that stays exact zero for that long after a re-arm is the only case that ends the call (r3). */
    private fun soundThenRestoredThenZeros(p: Ports, restoredAt: Long = 144_000L, zeroFrames: Int = 1_056_000) {
        p.ctl.push(first())
        p.pcm.push(patternMono(144_000)) // 3 s of sound: the gate passes (reference MIXED)
        p.ctl.push(TakeoverCtl.Event.Restored(restoredAt)) // a route change: the gate re-arms
        p.pcm.push(ByteArray(zeroFrames * 2)) // the new route is exact zero on its one channel
    }

    @Test(timeout = 20_000)
    fun `H1 - a fail after a restore re-arm ends the recording loudly instead of streaming a silent part 2 as resumed`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p)
        soundThenRestoredThenZeros(p)
        // Fallback only: on today's code the segment waits for a stop for 12 h, so the test ends it after 3 s and reads what it did.
        Thread { Thread.sleep(3_000); signal.set(TakeoverSignal.STOP); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertEquals("the claim was made after the first pass", 1, p.resumed.size)
        assertTrue("a loud early end, not a normal stop: $r", r is TakeoverResult.Ended)
        r as TakeoverResult.Ended
        assertEquals("SIDES_LOST_AFTER_RESTORE", r.end.name)
        assertTrue(r.resumed)
        assertTrue("the recorder was told to stop", p.stops.get() >= 1)
        assertTrue("the relay was cancelled", p.cancelCleared >= 1)
        assertTrue("the gate said FAIL after the PASS: ${p.gates}", p.gates.last() is GateVerdict.Fail)
    }

    @Test(timeout = 20_000)
    fun `H1 - a fail after a lost-audio GAP re-arm ends loudly too`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(first())
        p.pcm.push(patternMono(144_000))
        p.ctl.push(TakeoverCtl.Event.Gap(144_000L, 2_400L, TakeoverCtl.GapKind.OVERRUN))
        p.pcm.push(ByteArray(1_056_000 * 2)) // 22 s of exact zero after the re-arm: past the counted cap
        Thread { Thread.sleep(3_000); signal.set(TakeoverSignal.STOP); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertTrue("$r", r is TakeoverResult.Ended && r.end.name == "SIDES_LOST_AFTER_RESTORE")
    }

    @Test(timeout = 20_000)
    fun `r3 HIGH - 2_5 s of exact zero after a restore and then sound is a good call that keeps recording, never a loud end`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(first()); p.pcm.push(patternMono(144_000))
        p.ctl.push(TakeoverCtl.Event.Restored(144_000L))
        p.pcm.push(ByteArray(120_000 * 2)) // 2.5 s of digital zero while the route settles
        p.pcm.push(patternMono(144_000, from = 7)) // then sound
        Thread { awaitResumed(p); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(408_000, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertTrue("resumed and stopped normally, not ended loudly: $r", r is TakeoverResult.Stopped && r.resumed)
        assertTrue("the gate never failed: ${p.gates}", p.gates.none { it is GateVerdict.Fail })
    }

    @Test(timeout = 20_000)
    fun `r4 Kotlin M - a re-armed gate, then a long mute, then sound, keeps recording and is resumed (mute never ends a recording)`() {
        val mode = java.util.concurrent.atomic.AtomicReference(CountState.MUTED)
        val p = Ports(taken(), count = { mode.get() }); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p, gateMs = 400)
        p.ctl.push(first()); p.pcm.push(patternMono(14_400))
        p.ctl.push(TakeoverCtl.Event.Restored(14_400L)) // re-armed inside T5a, before any verdict
        p.pcm.push(ByteArray(48_000 * 2)) // 1 s muted
        Thread {
            Thread.sleep(1_300) // well past the segment's bound (400 ms), still muted
            mode.set(CountState.COUNT)
            p.pcm.push(patternMono(144_000, from = 7))
            awaitResumed(p); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(206_400, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof()
        }.start()
        val r = seg.run()
        assertTrue("muted time never ends the takeover, and the sound after it is resumed: $r", r is TakeoverResult.Stopped && r.resumed)
        assertTrue(p.gates.none { it is GateVerdict.Fail })
    }

    @Test(timeout = 20_000)
    fun `r4 - a re-armed gate with no mute and no verdict at the bound still ends, with the zero label (a dead side is not a mute)`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L
        val (seg, _) = segment(p, gateMs = 400)
        p.ctl.push(first()); p.pcm.push(patternMono(14_400))
        p.ctl.push(TakeoverCtl.Event.Restored(14_400L))
        p.pcm.push(ByteArray(9_600 * 2)) // 0.2 s of zero, then the stream stalls
        val r = seg.run()
        assertTrue("$r", r is TakeoverResult.GateFailed && r.fail == GateFail.SIDES_TIMEOUT_ZERO)
    }

    @Test(timeout = 20_000)
    fun `r4b - muted from the takeover on, past the bound, then sound, keeps recording and is resumed (the first check never ends for mute)`() {
        val mode = java.util.concurrent.atomic.AtomicReference(CountState.MUTED)
        val p = Ports(taken(), count = { mode.get() }); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p, gateMs = 400)
        p.ctl.push(first()); p.pcm.push(ByteArray(48_000 * 2)) // 1 s muted
        Thread {
            Thread.sleep(1_300) // three bounds of 400 ms, still muted (stand-in for 40 s)
            mode.set(CountState.COUNT)
            p.pcm.push(patternMono(144_000, from = 7))
            awaitResumed(p); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(192_000, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof()
        }.start()
        val r = seg.run()
        assertTrue("$r", r is TakeoverResult.Stopped && r.resumed)
        assertTrue(p.gates.none { it is GateVerdict.Fail })
    }

    @Test(timeout = 20_000)
    fun `r4b - muted until the call ends keeps the recording, claims nothing, and leaves the verdict to the end of the call`() {
        val p = Ports(taken(), count = { CountState.MUTED }); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p, gateMs = 400)
        p.ctl.push(first()); p.pcm.push(ByteArray(48_000 * 2))
        Thread {
            Thread.sleep(1_300)
            signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(48_000, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof()
        }.start()
        val r = seg.run()
        assertTrue("a normal end, nothing proven: $r", r is TakeoverResult.Stopped && !r.resumed)
        assertTrue("never claimed resumed", p.resumed.isEmpty())
        assertTrue("the gate never failed", p.gates.none { it is GateVerdict.Fail })
        assertEquals("the recording holds the muted second", (24_000 + 48_000) * 2, p.sink.snapshot().size)
    }

    @Test(timeout = 20_000)
    fun `r4c - an unreadable mute state with both sides alive is resumed, never ended`() {
        val p = Ports(taken(ch = 2), count = { CountState.UNREADABLE }); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p, gateMs = 400)
        p.ctl.push(TakeoverCtl.Event.First(1_500_000_000L, true, rate, 2)); p.pcm.push(stereoSeparated(3_000))
        Thread { awaitResumed(p); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(144_000, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertTrue("$r", r is TakeoverResult.Stopped && r.resumed)
    }

    @Test(timeout = 20_000)
    fun `r4c - an unreadable mute state with one side dead keeps the recording, claims nothing, and ends only with the call`() {
        val p = Ports(taken(ch = 2), count = { CountState.UNREADABLE }); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p, gateMs = 400)
        p.ctl.push(TakeoverCtl.Event.First(1_500_000_000L, true, rate, 2)); p.pcm.push(stereoWave(3_000, 8_000, 0, identical = false))
        Thread { Thread.sleep(1_300); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(144_000, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertTrue("$r", r is TakeoverResult.Stopped && !r.resumed)
        assertTrue(p.resumed.isEmpty()); assertTrue(p.gates.none { it is GateVerdict.Fail })
    }

    private fun stereoSeparated(ms: Int): ByteArray = stereoWave(ms, 8_000, 2_000, identical = false)
    private fun stereoMixed(ms: Int): ByteArray = stereoWave(ms, 5_000, 5_000, identical = true)
    private fun stereoWave(ms: Int, l: Int, r: Int, identical: Boolean): ByteArray {
        val frames = rate * ms / 1000
        val out = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val sl = if ((i / 50) % 2 == 0) l else -l
            val sr = if (identical) sl else if (((i + 25) / 50) % 2 == 0) r else -r
            out[4 * i] = sl.toByte(); out[4 * i + 1] = (sl shr 8).toByte(); out[4 * i + 2] = sr.toByte(); out[4 * i + 3] = (sr shr 8).toByte()
        }
        return out
    }

    @Test(timeout = 20_000)
    fun `r3 HIGH - separated on the built-in route, then mixed on Bluetooth after a restore, is a good call (route change)`() {
        val p = Ports(taken(ch = 2), reference = CaptureShape.SEPARATED, reroute = { CaptureShape.UNKNOWN }); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(TakeoverCtl.Event.First(1_500_000_000L, true, rate, 2))
        p.pcm.push(stereoSeparated(4_000))
        p.ctl.push(TakeoverCtl.Event.Restored(192_000L)) // earbuds connected: the new route is MIXED
        p.pcm.push(stereoMixed(4_000))
        Thread { awaitResumed(p); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(384_000, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertTrue("a route change is judged by the new route's own reference: $r", r is TakeoverResult.Stopped && r.resumed)
    }

    @Test(timeout = 20_000)
    fun `a stop after a passed gate is a normal end and keeps the claim`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(first()); p.pcm.push(patternMono(144_000))
        Thread { awaitResumed(p); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(144_000, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertTrue("$r", r is TakeoverResult.Stopped && r.resumed)
    }

    @Test(timeout = 20_000)
    fun `Kotlin M2 - the first failure is kept when a later re-arm turns the live verdict back to Pass, so the gate code is never lost to a cast`() {
        val p = Ports(taken()); val (seg, _) = segment(p)
        val hooks = seg.RelayHooks()
        val gate = BothSidesGate(1, rate, CaptureShape.MIXED, nowMs = { 0L })
        hooks.onGate(GateVerdict.Fail(GateFail.SIDES_ZERO, 0), gate)
        hooks.onGate(GateVerdict.Pass(shapeProven = true), gate)
        assertEquals(GateVerdict.Fail(GateFail.SIDES_ZERO, 0), hooks.firstFail)
        assertTrue("the live verdict is Pass again", hooks.gate is GateVerdict.Pass)
    }

    @Test(timeout = 20_000)
    fun `the first gap and a mid-stream gap reach the ports, with the clock and the length, for the always-on log`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(first(boottimeNs = 1_500_000_000L)); p.pcm.push(patternMono(144_000))
        p.ctl.push(TakeoverCtl.Event.Gap(144_000L, 2_400L, TakeoverCtl.GapKind.OVERRUN)); p.pcm.push(patternMono(48_000))
        p.ctl.push(TakeoverCtl.Event.Restored(192_000L)); p.pcm.push(patternMono(4_800))
        Thread { Thread.sleep(700); signal.set(TakeoverSignal.STOP); p.pcm.eof(); p.ctl.eof() }.start()
        seg.run()
        assertEquals(FirstGap.Clock.MEASURED, p.firsts.single().clock)
        assertEquals(500L, p.firsts.single().ms)
        assertEquals(listOf(TakeoverCtl.GapKind.OVERRUN to 50L), p.streamGaps)
        assertEquals(1, p.restores)
    }

    @Test(timeout = 20_000)
    fun `a claim carries the gate's proof flag to the ports, so the log and the notice are told what was proven`() {
        val p = Ports(taken()); p.audioEndNs = 1_000_000_000L
        val (seg, signal) = segment(p)
        p.ctl.push(first()); p.pcm.push(patternMono(144_000))
        Thread { awaitResumed(p); signal.set(TakeoverSignal.STOP); p.pcm.eof(); p.ctl.eof() }.start()
        seg.run()
        assertEquals("a MIXED reference proves on levels alone", listOf(true), p.resumedProven)
    }
}
