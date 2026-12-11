/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import com.baba.callvault.services.recording.callswitch.SwitchThresholds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 (BabApps #393): the recorder's composite source. Tagged samples: near 100, VOICE_CALL far 200, carrier sink 7, another app's audio 666. */
class CallCompositeTest {
    private val rate = 16_000
    private val slot = 20L
    private val frames = rate * 20 / 1000
    private val carrier = CarrierUidSet.build(1000, 1001, null, emptySet())

    private class Host : SinkHost {
        var opens = 0; var closes = 0
        override fun open(composite: CallComposite): SwitchCode { opens++; return SwitchCode.OK }
        override fun close() { closes++ }
    }

    private inner class Rig(nearCh: Int = 0) {
        var now = 0L
        val host = Host()
        val c = CallComposite(rate, nearCh, { now }, host)
        val out = ArrayList<CompositeOut>()
        fun stereo(near: Short, far: Short, nearCh: Int = 0) = ShortArray(frames * 2) { if (it % 2 == nearCh) near else far }
        /** One 20 ms step: VOICE_CALL arrives, the sink carries [sink] if not null, a clean player read begins every [pollMs] unless [uids] says another list. */
        fun step(sink: Short? = 7, uids: List<Int>? = listOf(1000), poll: Boolean = true, nearCh: Int = 0) {
            c.pushVc(now, stereo(100, 200, nearCh))
            if (sink != null) c.pushSink(now, ShortArray(frames) { sink })
            if (poll && (now % SwitchThresholds.PLAYER_POLL_MS == 0L)) c.onPlayerPoll(now, uids)
            now += slot
            out += c.drain()
        }
        fun run(ms: Long, sink: Short? = 7, uids: List<Int>? = listOf(1000)) { val end = now + ms; while (now < end) step(sink, uids) }
        fun pcm() = out.filterIsInstance<CompositeOut.Pcm>()
        fun farOf(p: CompositeOut.Pcm, nearCh: Int = 0) = p.stereo.filterIndexed { i, _ -> i % 2 != nearCh }.toSet()
        fun nearOf(p: CompositeOut.Pcm, nearCh: Int = 0) = p.stereo.filterIndexed { i, _ -> i % 2 == nearCh }.toSet()
    }

    @Test fun `with no sink selected the stream is VOICE_CALL unchanged and runs the delay behind`() {
        val r = Rig()
        r.run(SwitchThresholds.COMPOSITE_DELAY_MS - slot)
        assertTrue("nothing leaves before the delay", r.pcm().isEmpty())
        r.run(1_000)
        assertTrue(r.pcm().isNotEmpty())
        assertTrue(r.pcm().all { r.nearOf(it) == setOf<Short>(100) && r.farOf(it) == setOf<Short>(200) })
        assertTrue(r.out.none { it is CompositeOut.Swap })
    }

    @Test fun `a forward switch puts the sink on the far channel only, from its slot, and a switch back returns VOICE_CALL far`() {
        val r = Rig()
        assertEquals(SwitchCode.OK, r.c.openCandidate(carrier, 1))
        r.run(2_000)
        assertEquals(SwitchCode.OK, r.c.select(FarSrc.SINK, 1))
        val swapAt = r.now
        r.run(2_000)
        assertEquals(SwitchCode.OK, r.c.select(FarSrc.VC_FAR, 1))
        r.run(2_000)
        r.out += r.c.finish()
        val swaps = r.out.filterIsInstance<CompositeOut.Swap>()
        assertEquals(listOf(FarSrc.SINK, FarSrc.VC_FAR), swaps.map { it.far })
        assertTrue("near is on its own channel in every slot", r.pcm().all { r.nearOf(it) == setOf<Short>(100) })
        val fars = r.pcm().map { r.farOf(it) }
        assertEquals("a first span of VOICE_CALL far, then the sink, then VOICE_CALL far", true, fars.first() == setOf<Short>(200) && fars.contains(setOf<Short>(7)) && fars.last() == setOf<Short>(200))
        assertEquals("the far slots of the sink span number 2000 / 20", 100, fars.count { it == setOf<Short>(7) })
        assertTrue(swapAt > 0)
    }

    @Test fun `the near channel stays on its own channel when the map is B`() {
        val r = Rig(nearCh = 1)
        r.c.openCandidate(carrier, 1)
        repeat(100) { r.step(nearCh = 1) }
        r.c.select(FarSrc.SINK, 1)
        repeat(150) { r.step(nearCh = 1) }
        r.out += r.c.finish()
        assertTrue(r.pcm().all { r.nearOf(it, 1) == setOf<Short>(100) })
        assertTrue(r.pcm().any { r.farOf(it, 1) == setOf<Short>(7) })
    }

    @Test fun `a foreign player deselects the sink at once, closes it once, and none of its audio is in the output`() {
        val r = Rig()
        r.c.openCandidate(carrier, 1)
        r.run(1_000)
        r.c.select(FarSrc.SINK, 1)
        r.run(1_000)
        // another app's call starts: its audio rides the sink and its uid is live
        val before = r.now
        repeat(10) { r.step(sink = 666, uids = listOf(1000, 10123)) }
        r.run(2_000, sink = null, uids = listOf(1000))
        r.out += r.c.finish()
        assertFalse("not one foreign sample in the stream", r.pcm().any { p -> p.stereo.contains(666) })
        assertEquals(SinkPrivacyGuardReason.FOREIGN, SinkPrivacyGuardReason.of(r.c.closedBy))
        assertEquals(FarSrc.VC_FAR, r.c.far())
        assertEquals("closed once for the foreign player (the idempotent close may be repeated by the guard's own path only once)", 1, r.host.closes)
        assertTrue(before > 0)
        assertEquals(listOf(FarSrc.SINK, FarSrc.VC_FAR), r.out.filterIsInstance<CompositeOut.Swap>().map { it.far })
    }

    @Test fun `an unreadable player list also deselects and leaves no unverified sink audio`() {
        val r = Rig()
        r.c.openCandidate(carrier, 1); r.run(600); r.c.select(FarSrc.SINK, 1)
        repeat(20) { r.step(sink = 666, uids = null) }
        r.run(2_000, sink = null)
        r.out += r.c.finish()
        assertFalse(r.pcm().any { p -> p.stereo.contains(666) })
        assertEquals(FarSrc.VC_FAR, r.c.far())
    }

    @Test fun `a sink with no frames for a slot gives zeros on the far channel and counts them`() {
        val r = Rig()
        r.c.openCandidate(carrier, 1); r.run(600); r.c.select(FarSrc.SINK, 1)
        r.run(1_000, sink = null)
        r.out += r.c.finish()
        assertTrue(r.c.missingSinkSlots > 0)
        assertTrue(r.pcm().any { r.farOf(it) == setOf<Short>(0) })
        assertTrue(r.pcm().all { r.nearOf(it) == setOf<Short>(100) })
    }

    @Test fun `the end flushes every slot and zeros the far slots no clean read covered`() {
        val r = Rig()
        r.c.openCandidate(carrier, 1); r.run(600); r.c.select(FarSrc.SINK, 1)
        r.step(poll = false); r.step(poll = false)
        val before = r.pcm().size
        r.out += r.c.finish()
        assertEquals("every pushed slot left", 30 + 2, r.pcm().size - 0)
        assertTrue(r.pcm().size > before)
        assertTrue(r.pcm().takeLast(2).all { r.farOf(it) == setOf<Short>(0) })
    }

    @Test fun `no carrier set or no sink host refuses a candidate and a switch to the sink`() {
        val r = Rig()
        assertEquals(SwitchCode.UNAVAILABLE, r.c.openCandidate(null, 1))
        assertEquals(SwitchCode.UNAVAILABLE, r.c.select(FarSrc.SINK, 1))
        assertEquals(SwitchCode.UNAVAILABLE, CallComposite(rate, 0, { 0L }, null).openCandidate(carrier, 1))
        assertEquals(SwitchCode.REFUSED_NOT_CLEARED, r.c.selectMic(1))
    }

    @Test fun `a candidate close zeroes what is held and deselects`() {
        val r = Rig()
        r.c.openCandidate(carrier, 1); r.run(600); r.c.select(FarSrc.SINK, 1)
        repeat(10) { r.step(sink = 7, poll = false) }
        r.c.closeCandidate()
        r.run(2_000, sink = null)
        r.out += r.c.finish()
        assertEquals(FarSrc.VC_FAR, r.c.far())
        assertTrue(r.host.closes >= 1)
    }
    // ---- r5 Kotlin M3: no orphan sink after the stream ended ----

    @Test fun `a sink candidate is refused once the stream has ended and nothing is opened`() {
        val r = Rig()
        r.run(500)
        r.c.finish()
        assertEquals(SwitchCode.REFUSED_STOPPED, r.c.openCandidate(carrier, 1))
        assertEquals("the host opened nothing", 0, r.host.opens)
    }

    @Test fun `a sink that finished opening after the stream ended is closed, not left as an orphan`() {
        lateinit var c: CallComposite
        val host = object : SinkHost {
            var closes = 0
            override fun open(composite: CallComposite): SwitchCode { composite.finish(); return SwitchCode.OK } // the stream ends while the sink opens
            override fun close() { closes++ }
        }
        c = CallComposite(rate, 0, { 0L }, host)
        assertEquals(SwitchCode.REFUSED_STOPPED, c.openCandidate(carrier, 1))
        assertTrue("the host was closed", host.closes >= 1)
        assertFalse(c.sinkLive)
    }

    // ---- r5 M4: the queue is capped, a wrong timestamp never stalls the capture ----

    @Test fun `slots stamped in the future leave by arrival once the queue passes its cap, so the capture is never stalled`() {
        val r = Rig()
        val future = 10 * 60_000L // a placement ten minutes ahead of the clock
        var fed = 0
        repeat(600) {
            r.c.pushVc(future + it * slot, r.stereo(100, 200))
            fed++; r.now += slot
            r.out += r.c.drain()
        }
        val maxPending = ((SwitchThresholds.COMPOSITE_DELAY_MS + SwitchThresholds.COMPOSITE_QUEUE_SLACK_MS) / slot).toInt()
        assertTrue("at most the cap is still waiting: out=${r.pcm().size} fed=$fed", fed - r.pcm().size <= maxPending)
        assertTrue(r.pcm().isNotEmpty())
    }

}

private enum class SinkPrivacyGuardReason {
    FOREIGN, OTHER;
    companion object { fun of(r: com.baba.callvault.services.recording.callswitch.SinkPrivacyGuard.CloseReason?) = if (r == com.baba.callvault.services.recording.callswitch.SinkPrivacyGuard.CloseReason.FOREIGN_PLAYER) FOREIGN else OTHER }

}
