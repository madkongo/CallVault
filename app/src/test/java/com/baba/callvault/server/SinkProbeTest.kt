/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 round 3: the far probe of a handoff call, over a fake sink. Its rule: only the sink opens, nothing is recorded, every exit releases it. */
class SinkProbeTest {
    private val carrier = CarrierUidSet.build(1000, 1001, null, emptySet())

    private class Sink(val level: Short, val rateHz: Int = 16_000, val failAfterReads: Int = Int.MAX_VALUE) : SinkSource {
        override val sampleRate = rateHz
        override val channels = 1
        val released = AtomicInteger()
        var reads = 0
        override fun read(buf: ShortArray, off: Int, len: Int): Int { if (reads++ >= failAfterReads) return -1; for (i in 0 until len) buf[off + i] = level; return len }
        override fun timestamp(): Pair<Long, Long>? = null
        override fun stop() {}
        override fun release() { released.incrementAndGet() }
    }

    /** A clock that moves 5 ms per look: a probe that never ends would still stop at its own bound. */
    private class Tick { var t = 0L; fun now(): Long { t += 5; return t } }

    private fun probe(sink: Sink?, uids: () -> List<Int>?, bound: Long = 6_000, tick: Tick = Tick()) =
        SinkProbe(openSink = { sink }, readUids = uids, nowMs = tick::now, boundMs = bound)

    @Test fun `a sink with sound is HEARD as soon as two seconds of it were seen, with the envelope after the start time`() {
        val sink = Sink(level = 3_000)
        val a = probe(sink, { listOf(1000) }).probe(carrier) { false }
        assertEquals(SwitchCode.HEARD, a.code)
        assertTrue("start-envelope: ${a.envelopeHex.take(20)}", Regex("""\d+-[0-9a-f]+""").matches(a.envelopeHex))
        assertEquals("released in finally", 1, sink.released.get())
    }

    @Test fun `the probe never makes a blocking read, so its bound holds when the sink stalls`() {
        val stalled = object : SinkSource {
            override val sampleRate = 16_000
            override val channels = 1
            val released = AtomicInteger()
            override fun read(buf: ShortArray, off: Int, len: Int): Int = throw AssertionError("a blocking read in the probe")
            override fun readNow(buf: ShortArray, off: Int, len: Int): Int = 0
            override fun timestamp(): Pair<Long, Long>? = null
            override fun stop() {}
            override fun release() { released.incrementAndGet() }
        }
        val a = SinkProbe(openSink = { stalled }, readUids = { listOf(1000) }, nowMs = Tick()::now, boundMs = 300).probe(carrier) { false }
        assertEquals(SwitchCode.SILENT, a.code)
        assertEquals(1, stalled.released.get())
    }

    @Test fun `a silent sink is SILENT at the bound, and the sink is released`() {
        val sink = Sink(level = 0)
        assertEquals(SwitchCode.SILENT, probe(sink, { listOf(1000) }).probe(carrier) { false }.code)
        assertEquals(1, sink.released.get())
    }

    @Test fun `another app's call player makes it APP_VC_PLAYER and nothing of the sink is reported`() {
        val sink = Sink(level = 3_000)
        val a = probe(sink, { listOf(1000, 10234) }).probe(carrier) { false }
        assertEquals(SwitchCode.APP_VC_PLAYER, a.code)
        assertEquals("", a.envelopeHex)
        assertEquals(1, sink.released.get())
    }

    @Test fun `an unreadable player list, no carrier set, a sink that will not open or a failed read are all UNAVAILABLE - nothing is guessed`() {
        assertEquals(SwitchCode.UNAVAILABLE, probe(Sink(3_000), { null }).probe(carrier) { false }.code)
        assertEquals(SwitchCode.UNAVAILABLE, probe(Sink(3_000), { listOf(1000) }).probe(null) { false }.code)
        assertEquals(SwitchCode.UNAVAILABLE, probe(null, { listOf(1000) }).probe(carrier) { false }.code)
        val failing = Sink(3_000, failAfterReads = 2)
        assertEquals(SwitchCode.UNAVAILABLE, probe(failing, { listOf(1000) }).probe(carrier) { false }.code)
        assertEquals(1, failing.released.get())
    }

    @Test fun `a cancel stops it at once with the sink released`() {
        val sink = Sink(level = 0)
        val a = probe(sink, { listOf(1000) }).probe(carrier) { true }
        assertEquals(SwitchCode.UNAVAILABLE, a.code)
        assertEquals(1, sink.released.get())
    }
}
