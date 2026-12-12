/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import com.baba.callvault.services.recording.callswitch.CompositeTraceLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D3 round 4 (BabApps #393): the recorder's own records for the tester's V-rows that round 3 left without a caller: VOICE_CALL's channel levels (at the start and every 10 s), the
 * far players' class, the far shift, the untrusted timestamp and the gap marks. Each is asserted where the app reads it (`CompositeTraceLines`), through the real composite.
 */
class CompositeReportRecordsTest {
    private val rate = 16_000
    private val slot = rate * 20 / 1000
    private val carrier = CarrierUidSet.build(1000, 1001, null, emptySet())
    private val noHost = object : SinkHost { override fun open(composite: CallComposite) = SwitchCode.OK; override fun close() {} }

    private class Rig(private val rate: Int, host: SinkHost, val trace: CompositeTrace = CompositeTrace()) {
        var now = 1_000L
        val c = CallComposite(rate, 0, { now }, host, delayMs = 0, trace = trace, initialFar = FarSrc.VC_FAR)
        fun step(near: Short, far: Short, sink: Short? = null) {
            val n = rate * 20 / 1000
            c.pushVc(now, ShortArray(n * 2) { if (it % 2 == 0) near else far })
            if (sink != null) c.pushSink(now, ShortArray(n) { sink })
            now += 20
            c.drain()
        }
    }

    private fun lines(t: CompositeTrace) = CompositeTraceLines.parse(t.dump()).map { it.render() }

    @Test fun `VOICE_CALL's channel levels are told once at the start and then every 10 seconds, with each channel's own peak`() {
        val r = Rig(rate, noHost)
        repeat(60) { r.step(near = 3000, far = 0) } // 1.2 s: the start line
        assertEquals(lines(r.trace).toString(), 1, lines(r.trace).count { it.startsWith("vc levels: START") })
        val start = lines(r.trace).first { it.startsWith("vc levels: START") }
        assertTrue(start, start.contains("ch0 peak=3000") && start.contains("ch1 peak=0"))
        repeat(500) { r.step(near = 3000, far = 1200) } // 10 s more: one periodic line
        val every = lines(r.trace).filter { it.startsWith("vc levels: EVERY") }
        assertEquals(lines(r.trace).toString(), 1, every.size)
        assertTrue(every[0], every[0].contains("ch0 peak=3000") && every[0].contains("ch1 peak=1200"))
    }

    @Test fun `the start line of a long call is not pushed out by the periodic ones`() {
        val r = Rig(rate, noHost, CompositeTrace(maxPeriodic = 3, maxPinned = 8))
        repeat(60) { r.step(3000, 0) }
        repeat(500 * 8) { r.step(3000, 100) } // eight 10 s periods against a ring of three
        val all = lines(r.trace)
        assertEquals(all.toString(), 1, all.count { it.startsWith("vc levels: START") })
        assertTrue(all.toString(), all.count { it.startsWith("vc levels: EVERY") } <= 3)
    }

    @Test fun `the far players' class is told when it changes, without a uid`() {
        val r = Rig(rate, noHost)
        assertEquals(SwitchCode.OK, r.c.openCandidate(carrier, 1))
        r.c.onPlayerPoll(r.now, emptyList())
        r.c.onPlayerPoll(r.now + 200, emptyList()) // unchanged: not told again
        r.c.onPlayerPoll(r.now + 400, listOf(1000))
        r.c.onPlayerPoll(r.now + 600, listOf(1000, 10234))
        val said = lines(r.trace).filter { it.startsWith("far player class:") }
        assertEquals(said.toString(), listOf("NONE_LIVE", "SYSTEM", "OUTSIDE"), said.map { it.substringAfter("class: ").substringBefore(" ") })
        assertTrue(said.toString(), said.none { it.contains("10234") || it.contains("1000") })
    }

    @Test fun `an unreadable player list is UNREADABLE, never none`() {
        val r = Rig(rate, noHost)
        r.c.openCandidate(carrier, 1)
        r.c.onPlayerPoll(r.now, null)
        assertTrue(lines(r.trace).toString(), lines(r.trace).any { it.contains("UNREADABLE") })
    }

    @Test fun `a switch to the sink says the far shift was not applied and not measured`() {
        val r = Rig(rate, noHost)
        r.c.openCandidate(carrier, 1)
        repeat(20) { r.step(100, 200, sink = 7) }
        r.c.select(FarSrc.SINK, 1)
        repeat(20) { r.step(100, 200, sink = 7) }
        assertTrue(lines(r.trace).toString(), lines(r.trace).any { it == "far shift 0ms measured=false" })
    }

    @Test fun `a capture placed by its read moment says its timestamp is unavailable, once`() {
        val r = Rig(rate, noHost)
        val driver = CompositeDriver(r.c, rate) { 5_000_000_000L }
        repeat(3) { driver.push(ByteArray(slot * 4 * 5), slot * 4 * 5) } // no refreshClock ever happened
        assertEquals(lines(r.trace).toString(), 1, lines(r.trace).count { it == "stream timestamp unavailable: pairing untrusted" })
    }

    @Test fun `a lost span becomes a gap mark at its place on the composite's own timeline, and parses for the details file`() {
        val r = Rig(rate, noHost)
        repeat(50) { r.step(100, 200) } // 1 s out
        r.c.pushGap(r.now, rate / 2L) // 500 ms lost here
        repeat(50) { r.step(100, 200) }
        r.c.drain()
        val gaps = CompositeTraceLines.gaps(r.trace.dump())
        assertEquals(gaps.toString(), 1, gaps.size)
        assertEquals(1_000L, gaps[0].startMs)
        assertEquals(500L, gaps[0].lengthMs)
    }

    @Test fun `gap records that do not parse are dropped`() {
        assertTrue(CompositeTraceLines.gaps("c1;GAP;NONE;x;5;0;0\nc1;GAP;NONE;-1;5;0;0\nc1;GAP;NONE;3;0;0;0\nv9;GAP;NONE;1;5;0;0\njunk").isEmpty())
    }

    @Test fun `the largest offset of the records is the summary's maxoffset, none is zero`() {
        assertEquals(40L, CompositeTraceLines.maxOffsetMs("c1;OFFSET;VC_CH0:SINK;40;0;1;1\nc1;OFFSET;VC_CH0:SINK;25;0;1;1"))
        assertEquals(0L, CompositeTraceLines.maxOffsetMs(null))
    }
}
