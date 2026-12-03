/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import android.os.ParcelFileDescriptor
import com.baba.callvault.server.TakeoverCode
import com.baba.callvault.server.TakeoverCtl
import com.baba.callvault.server.TakeoverReply
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D3 round 3 (BabApps #393, round 2's risk): a gate verdict that follows a far-source change (`Swapped`) judges the FAR channel only. It is the
 * route's to act on (back to VOICE_CALL's far), never a segment end: the capture runs on and a declared failure tells the user. Through the real
 * relay and the real gate, with fake ports.
 */
class TakeoverSegmentSwapTest {
    private val rate = 8_000

    private class Ports : TakeoverSegment.Ports {
        val ctl = BlockingBytes(); val pcm = BlockingBytes(); val sink = RecordingSink()
        val pipes = TakeoverSegment.Pipes(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        val stops = AtomicInteger(); val gates = ArrayList<GateVerdict>(); val farGates = ArrayList<GateVerdict>(); val resumed = ArrayList<Long>()
        override fun createPipes() = pipes
        override fun ask(pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor): String = TakeoverReply(TakeoverCode.TAKEN, 8_000, 2).encode()
        override fun stopRecorder() { stops.incrementAndGet() }
        override fun newRelay(pcmIn: ParcelFileDescriptor, ctlIn: ParcelFileDescriptor, shape: TakeoverReply, hooks: TakeoverSegment.RelayHooks) =
            TakeoverStreamRelay(pcm, ctl, sink, 2, 8_000, { ch, r -> BothSidesGate(ch, r, CaptureShape.MIXED, System::currentTimeMillis, { _, _ -> }, { null }) }, { CountState.COUNT }, hooks)
        override fun markGapNext(frames: Long) {}
        override fun markGapAtStream(streamOutFrame: Long, frames: Long) {}
        override fun streamGap(kind: TakeoverCtl.GapKind, ms: Long) {}
        override fun streamRestored() {}
        override fun firstFrame(gap: FirstGap.Result) {}
        override fun gateVerdict(verdict: GateVerdict, measured: CaptureShape, identicalPercent: Int, countedMs: Long) { gates += verdict }
        override fun farGateVerdict(verdict: GateVerdict, countedMs: Long) { farGates += verdict }
        override fun boottimeNowNs() = 1_000_000_000L
        override fun audioEndBoottimeNs() = 1_000_000_000L
        override fun targetRate() = 8_000
        override fun registerCancel(cancel: (() -> Unit)?) {}
        val tails = ArrayList<Long>()
        override fun addTail(ms: Long) { tails += ms }
        override fun compositeDelayMs() = 1_000L
        override fun resumed(gapMs: Long, shapeProven: Boolean) { resumed += gapMs }
        override fun log(event: String) {}
    }

    /** Interleaved stereo, [ms] long: channel 0 a sound, channel 1 a sound when [farSound], else exact zeros. */
    private fun stereo(ms: Int, farSound: Boolean): ByteArray {
        val frames = rate * ms / 1000
        val out = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val a = 3_000 + (i % 400); val b = if (farSound) 2_500 + (i % 300) else 0
            out[4 * i] = a.toByte(); out[4 * i + 1] = (a shr 8).toByte(); out[4 * i + 2] = b.toByte(); out[4 * i + 3] = (b shr 8).toByte()
        }
        return out
    }

    private fun first() = TakeoverCtl.Event.First(1_000_000_000L, true, rate, 2)

    @Test(timeout = 60_000)
    fun `a far-only gate that fails after a swap is told to the route and never ends the segment`() {
        val p = Ports(); val signal = TakeoverSignal()
        val seg = TakeoverSegment(p, signal, 2_000, 2_000, 30_000)
        p.ctl.push(first())
        p.pcm.push(stereo(3_000, farSound = true))                       // the first gate passes
        p.ctl.push(TakeoverCtl.Event.Swapped(3L * rate, 0L, true, 1, false)) // the far source changes at 3 s: the far side then reads zeros
        p.pcm.push(stereo(22_000, farSound = false))                     // 22 s of a far side at exact zero: the far gate's 20 s cap passes
        Thread {
            Thread.sleep(2_500) // the relay has read everything by now (a pipe fed from memory)
            signal.set(TakeoverSignal.STOP)
            p.ctl.push(TakeoverCtl.Event.End(25L * rate, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof()
        }.start()
        val r = seg.run()
        assertTrue("a stop ended it, never the far gate: $r", r is TakeoverResult.Stopped && r.resumed)
        assertEquals("the recorder was stopped once, by the stop alone", 1, p.stops.get())
        assertTrue("the far gate's failure reached the route: ${p.farGates}", p.farGates.any { it is GateVerdict.Fail && it.channel == 1 })
        assertEquals("the first verdict stayed the segment's: one Pass and nothing else", 1, p.gates.size)
    }

    @Test(timeout = 60_000)
    fun `a swap before the first gate has passed leaves that verdict to the segment`() {
        val p = Ports(); val signal = TakeoverSignal()
        val seg = TakeoverSegment(p, signal, 2_000, 2_000, 30_000)
        p.ctl.push(first())
        p.pcm.push(stereo(500, farSound = true))
        p.ctl.push(TakeoverCtl.Event.Swapped(rate / 2L, 0L, true, 1, true)) // at 0.5 s, before 2 s of sound could pass the first gate
        p.pcm.push(stereo(3_000, farSound = true))
        Thread {
            Thread.sleep(1_500)
            signal.set(TakeoverSignal.STOP)
            p.ctl.push(TakeoverCtl.Event.End(7L * rate, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof()
        }.start()
        val r = seg.run()
        assertTrue("the segment saw the gate pass: $r", r is TakeoverResult.Stopped && r.resumed)
        assertEquals(1, p.gates.size)
        assertTrue("no far-only verdict was split off", p.farGates.isEmpty())
    }

    @Test(timeout = 60_000)
    fun `a recorder that dies takes at most the composite's delay with it, and the app counts it as a tail`() {
        val p = Ports(); val signal = TakeoverSignal()
        val seg = TakeoverSegment(p, signal, 2_000, 2_000, 30_000)
        p.ctl.push(first())
        p.pcm.push(stereo(3_000, farSound = true))
        p.pcm.eof(); p.ctl.eof() // the pipes end with no END record and no stop: the recorder is gone
        val r = seg.run()
        assertTrue("$r", r is TakeoverResult.Ended && r.end == RelayEnd.RECORDER_GONE)
        assertEquals("the held tail is counted, bounded by the delay", listOf(1_000L), p.tails)
    }

    @Test(timeout = 60_000)
    fun `a stop is not a death - no tail is added when the call ended normally`() {
        val p = Ports(); val signal = TakeoverSignal()
        val seg = TakeoverSegment(p, signal, 2_000, 2_000, 30_000)
        p.ctl.push(first()); p.pcm.push(stereo(3_000, farSound = true))
        Thread { Thread.sleep(1_000); signal.set(TakeoverSignal.STOP); p.ctl.push(TakeoverCtl.Event.End(3L * rate, TakeoverCtl.EndReason.STOP)); p.pcm.eof(); p.ctl.eof() }.start()
        val r = seg.run()
        assertTrue("$r", r is TakeoverResult.Stopped)
        assertTrue(p.tails.isEmpty())
    }
}
