/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 round 3: the small parts around the composite, each through its real entry. */
class CompositeSupportTest {
    private val rate = 16_000
    private val slot = rate * 20 / 1000
    private val carrier = CarrierUidSet.build(1000, 1001, null, emptySet())

    // ---- the K1 source string -------------------------------------------------------------------------------------------------------------------------------

    @Test fun `a COMPOSITE source carries the user's channel and the carrier set, and a missing or odd part is not a composite`() {
        val text = CompositeSource.encode(1, carrier)
        val spec = CompositeSource.parse(text)!!
        assertEquals(1, spec.nearChannel)
        assertEquals(carrier.uids, spec.uids.uids)
        for (bad in listOf("COMPOSITE", "COMPOSITE;uids=1000;ims=0", "COMPOSITE;near=2;uids=1000;ims=0", "COMPOSITE;near=0", "voice-call", null)) assertNull("$bad", CompositeSource.parse(bad))
    }

    @Test fun `a plain takeover keeps its source word and a bad COMPOSITE is refused before anything is released`() {
        assertFalse(CompositeSource.isComposite("voice-call"))
        assertTrue(CompositeSource.isComposite("COMPOSITE;near=0;uids=1000;ims=0"))
        val pcm: android.os.ParcelFileDescriptor = mockk(relaxed = true); val ctl: android.os.ParcelFileDescriptor = mockk(relaxed = true)
        val state = TakeoverState { 0L }
        val deps = object : TakeoverDeps {
            val calls = ArrayList<String>()
            override fun isRecording() = false; override fun hasVoipSession() = false
            override fun releaseHeld() { calls += "release" }; override fun releaseHeldForProof() { calls += "releaseForProof" }
            override fun prove(sessions: Set<Int>, shouldStop: () -> Boolean): ProofResult { calls += "prove"; return ProofResult.Proven }
            override fun readMode(): ModeRead { calls += "mode"; return ModeRead.IN_CALL }
            override fun open(source: String, rate: Int, channels: Int): OpenResult { calls += "open"; return OpenResult(null, OpenFailure.OPEN_FAILED) }
        }
        val feed = object : TakeoverFeedPort {
            override fun install(record: TakeoverRecord, allowed: () -> Boolean) = false
            override fun start(capture: OpenedCapture, pcmOut: android.os.ParcelFileDescriptor, ctlOut: android.os.ParcelFileDescriptor) {}
            override fun stop() {}
        }
        val gate = Any()
        synchronized(gate) { state.onDelivery() }
        val takeover = CaptureTakeover(state, gate, deps, feed, TakeoverTrace())
        val reply = takeover.takeOver(pcm, ctl, "COMPOSITE;uids=1000;ims=0", 48_000, 2, 1L) // no near=
        assertEquals(TakeoverCode.REFUSED_BAD_ARGS, reply.code)
        assertTrue("nothing was released, proved or opened", deps.calls.isEmpty())
    }

    // ---- the runs ---------------------------------------------------------------------------------------------------------------------------------------------

    @Test fun `the four runs count exact zero windows per stream, never before a window closes, and a closed sink is unknown not fresh`() {
        val published = ArrayList<LongArray>()
        val runs = CompositeRuns(rate) { published += it }
        assertEquals("nothing measured yet", listOf(-1L, -1L, -1L, -1L), runs.snapshot().toList())
        // near (ch0) has sound, VOICE_CALL far (ch1) is zero: 5 slots = 100 ms = one window
        repeat(5) { runs.vc(ShortArray(slot * 2) { if (it % 2 == 0) 100 else 0 }, nearCh = 0) }
        assertEquals(listOf(0L, -1L, 100L, -1L), runs.snapshot().toList())
        repeat(5) { runs.vc(ShortArray(slot * 2) { if (it % 2 == 0) 100 else 0 }, nearCh = 0) }
        assertEquals("a second window of zeros on VOICE_CALL's far", 200L, runs.snapshot()[2])
        runs.sinkOpened(); repeat(5) { runs.sink(ShortArray(slot) { 7 }) }
        assertEquals("sound on the sink: its run is 0", 0L, runs.snapshot()[3])
        runs.sinkClosed()
        assertEquals("a closed sink reads unknown, not its last value", -1L, runs.snapshot()[3])
        assertTrue(published.isNotEmpty())
        // the near channel on 1: the same samples read the other way round
        val r2 = CompositeRuns(rate) {}
        repeat(5) { r2.vc(ShortArray(slot * 2) { if (it % 2 == 0) 100 else 0 }, nearCh = 1) }
        assertEquals("ch0 is now the far side and has sound; the near side (ch1) is zero", listOf(100L, -1L, 0L, -1L), r2.snapshot().toList())
    }

    @Test fun `a composite publishes the six values and a plain capture's channel runs are not filed as near or far`() {
        com.baba.callvault.server.LiveCaptureZeroRun.clear()
        val session = com.baba.callvault.server.LiveCaptureZeroRun.begin()
        session.publishChannels(5_000, 0)
        // the recorder's answer never guesses the user's channel for a plain capture: only a composite's own four
        assertEquals(listOf(-1L, -1L, -1L, -1L), com.baba.callvault.server.LiveCaptureZeroRun.readCompositeRuns().toList())
        // the app (which knows its channel map) reads them as near or far
        val six = com.baba.callvault.server.LiveCaptureZeroRun.readSix(nearChannel = 1)
        assertEquals("near = ch1, far = ch0", listOf(0L, 5_000L, 5_000L, -1L), six.drop(2))
        session.publishComposite(longArrayOf(0L, 6_000L, 6_000L, 100L))
        assertEquals(listOf(0L, 6_000L, 6_000L, 100L), com.baba.callvault.server.LiveCaptureZeroRun.readCompositeRuns().toList())
        assertEquals(6, com.baba.callvault.server.LiveCaptureZeroRun.readSix(0).size)
        com.baba.callvault.server.LiveCaptureZeroRun.clear()
    }

    @Test fun `the meter reports each channel's own zero run from the stream's start`() {
        val seen = ArrayList<Pair<Long, Long>>()
        val meter = CaptureLevelMeter(2, 8_000, null, null) { a, b -> seen += a to b }
        val frames = 800 // one 100 ms window
        val pcm = ByteArray(frames * 4)
        for (f in 0 until frames) { pcm[4 * f] = 50; pcm[4 * f + 2] = 0 } // ch0 sound, ch1 exact zero
        meter.accept(pcm, pcm.size); meter.accept(pcm, pcm.size)
        assertEquals(listOf(0L to 100L, 0L to 200L), seen)
    }

    // ---- the holder ---------------------------------------------------------------------------------------------------------------------------------------------

    @Test fun `with no composite every switch action is REFUSED_NO_COMPOSITE, and a direct token binds once`() {
        val holder = CompositeHolder()
        assertEquals(SwitchCode.REFUSED_NO_COMPOSITE, holder.openCandidate(carrier, 1))
        assertEquals(SwitchCode.REFUSED_NO_COMPOSITE, holder.select(FarSrc.SINK, 1))
        assertNull(holder.directGeneration(7L))
        val c = CallComposite(rate, 0, { 0L }, null, nearKnown = false)
        val gen = holder.set(c)
        assertNull("token 0 is never a call", holder.directGeneration(0L))
        assertEquals(gen, holder.directGeneration(7L))
        assertEquals("the same token again", gen, holder.directGeneration(7L))
        assertNull("another token is a late ask of another call", holder.directGeneration(8L))
        holder.clear(c)
        assertNull(holder.directGeneration(7L))
    }

    @Test fun `a sink is never selected before the app has said which channel is the user's`() {
        val c = CallComposite(rate, 0, { 0L }, null, nearKnown = false)
        assertEquals(SwitchCode.REFUSED_BAD_ARGS, c.openCandidate(carrier, 1))
        assertEquals(SwitchCode.REFUSED_BAD_ARGS, c.select(FarSrc.SINK, 1))
        c.setNearChannel(1)
        assertEquals(1, c.nearCh)
        c.setNearChannel(0)
        assertEquals("the user's side does not change mid-call", 1, c.nearCh)
    }

    @Test fun `the switch hands the app's near channel to the composite before anything else runs`() {
        val c = CallComposite(rate, 0, { 0L }, null, nearKnown = false)
        val holder = CompositeHolder(); holder.set(c)
        val sw = CallSourceSwitch(
            deps = object : SwitchDeps {
                override fun nowMs() = 0L
                override fun callGeneration(callToken: Long) = holder.directGeneration(callToken)
                override fun otherCaptureRunning() = false
                override fun mixState() = MixState.READY
                override fun micNearCleared() = false
            },
            enabled = { true }, composite = holder, probePort = null,
        )
        val reply = sw.switchCallSource("SINK;near=1;${carrier.encode()}", 5L, 1, CallSourceSwitch.FLAG_CHECK)
        assertEquals(SwitchCode.READY, reply.code)
        assertEquals(1, c.nearCh); assertTrue(c.nearKnown)
    }

    // ---- the driver ---------------------------------------------------------------------------------------------------------------------------------------------

    @Test fun `a read that is not whole slots keeps its remainder for the next one and no sample is lost or doubled`() {
        var now = 0L
        val composite = CallComposite(rate, 0, { now }, null, delayMs = 0)
        val driver = CompositeDriver(composite, rate) { now * 1_000_000L }
        val total = slot * 3 // three whole slots, fed as 100 + 400 + 460 frames
        val src = ByteArray(total * 4) { (it % 100).toByte() }
        val outBytes = java.io.ByteArrayOutputStream()
        var off = 0
        for (frames in listOf(100, 400, total - 500)) {
            val chunk = src.copyOfRange(off, off + frames * 4); off += frames * 4; now += 20
            for (p in driver.push(chunk, chunk.size)) if (p is DrivenPart.Pcm) outBytes.write(p.bytes)
        }
        now += 1_000
        for (p in driver.finish()) if (p is DrivenPart.Pcm) outBytes.write(p.bytes)
        assertTrue("the composed stream is the input, byte for byte (VOICE_CALL far, near untouched)", outBytes.toByteArray().contentEquals(src))
    }

    // ---- the tester's report lines, from the recorder's own records ------------------------------------------------------------------------------------------

    @Test fun `the composite says its offset at the start and its privacy events as typed lines the app can print`() {
        var now = 1_000L
        val trace = CompositeTrace()
        val host = object : SinkHost { override fun open(composite: CallComposite) = SwitchCode.OK; override fun close() {} }
        val c = CallComposite(rate, 0, { now }, host, delayMs = 0, trace = trace)
        assertEquals(SwitchCode.OK, c.openCandidate(carrier, 1))
        repeat(10) { c.pushVc(now, ShortArray(slot * 2) { 5 }); c.pushSink(now, ShortArray(slot) { 7 }); now += 20; c.drain() }
        c.onPlayerPoll(now, listOf(1000, 10234)) // another app: the sink closes, and says so
        val lines = com.baba.callvault.services.recording.callswitch.CompositeTraceLines.parse(trace.dump()).map { it.render() }
        assertTrue("an offset line: $lines", lines.any { it.contains("VC_CH0") })
        assertTrue("a sink-closed line naming the reason and no player: $lines", lines.any { it.contains("FOREIGN_PLAYER") })
        assertTrue("no uid in any line: $lines", lines.none { it.contains("10234") || it.contains("1000") })
    }

    @Test fun `a trace line that does not parse is dropped, never printed as text`() {
        val lines = com.baba.callvault.services.recording.callswitch.CompositeTraceLines.parse("c1;OFFSET;BAD:WORDS;1;2;3;4\nc1;OFFSET;VC_CH0:SINK;x;2;3;4\nv9;OFFSET;VC_CH0:SINK;1;2;3;4\nc1;SINK_CLOSED;NOT_A_REASON;1;2;0;0\ngarbage")
        assertTrue(lines.isEmpty())
    }
}
