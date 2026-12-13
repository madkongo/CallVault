/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #569: a dead direct capture record is released and reopened while a call is up, and the lost time is filled with silence.
 * The loop under test is the production [DirectReadLoop] over the production queue and slot; the record, the clock and the audio
 * service's mode are scripted ([LoopHarness]).
 */
class DirectReadLoopTest {
    private val inCall = CallMode.IN_CALL
    private val frameMs = 48L

    private fun openedAt(h: LoopHarness, n: Int): Long = Regex("open#$n@(\\d+)").find(h.events.joinToString())!!.groupValues[1].toLong()

    @Test
    fun `a dead record is released and not read in a spin`() {
        val h = LoopHarness(stopAtMs = 11_000, firstScript = Script.diesAt(10_000))

        h.run()

        // The decision waits for a read that started after the fifth failed read (the watch's own spacing is 250 ms): at 20 ms a read that is about 15 reads, then the record is released.
        assertTrue("a dead record was read ${h.first.deadReads} times; it must be a few dozen at most", h.first.deadReads <= 40)
        assertEquals("the loop releases the dead record itself, not only the stop", 1, h.releasesWhenLoopEnded[1])
    }

    @Test
    fun `the old record is released before any open, so there are never two voice captures`() {
        val h = LoopHarness(stopAtMs = 20_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()))

        h.run()

        val disposeAt = h.events.indexOf("dispose#1")
        val openAt = h.events.indexOfFirst { it.startsWith("open#1") }
        assertTrue("no open happened: ${h.events}", openAt >= 0)
        assertTrue("the dead record must go before the open: ${h.events}", disposeAt in 0 until openAt)
    }

    @Test
    fun `a death with the call still up reopens and fills exactly the dead time with silence`() {
        val h = LoopHarness(stopAtMs = 20_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()))

        val d = h.run()

        assertEquals("one reopen", 1, h.openCalls)
        assertEquals(2, h.ports.size)
        assertTrue("audio from the new record reaches the queue", h.ports[1].reads > 10)
        val t0 = h.first.lastGoodEndMs
        val t1 = openedAt(h, 1)
        val expected = (t1 - t0) * frameMs
        assertTrue("fill ${d.gapFrames} vs the dead span ${t1 - t0} ms = $expected frames", kotlin.math.abs(d.gapFrames - expected) <= 5 * frameMs)
        assertTrue("the run is closed as recovered: ${h.readFaultLines}", h.readFaultLines.single().contains("recoveredMs="))
        assertTrue("a recovered gap is not an unrecovered run: ${h.readFaultLines}", h.readFaultLines.single().contains("longestRunMs=0"))
    }

    @Test
    fun `a call that has ended is never reopened and nothing is filled, even though the old record is released`() {
        val h = LoopHarness(
            stopAtMs = 30_000, firstScript = Script.diesAt(22_000), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 20_000) CallMode.IN_CALL else CallMode.NORMAL },
        )

        val d = h.run()

        assertEquals("the dead record is released at once (the mic op goes off)", 1, h.releasesWhenLoopEnded[1])
        assertEquals("no open after hang-up", 0, h.openCalls)
        assertEquals("no fill after hang-up", 0L, d.gapFrames)
    }

    @Test
    fun `an unreadable mode means no open and no fill, and the line says mode-unreadable`() {
        val h = LoopHarness(stopAtMs = 20_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()), modeAt = { null })

        val d = h.run()

        assertEquals("an unreadable mode never lets go of the only record (it may come back by itself)", 0, h.releasesWhenLoopEnded[1])
        assertEquals(0, h.openCalls)
        assertEquals(0L, d.gapFrames)
        assertTrue(h.recoveryText().contains("mode-unreadable(null)"))
    }

    @Test
    fun `a hang-up is recorded as call-ended in the line`() {
        val h = LoopHarness(stopAtMs = 30_000, firstScript = Script.diesAt(22_000), modeAt = { if (it < 20_000) CallMode.IN_CALL else CallMode.NORMAL })

        h.run()

        assertTrue(h.recoveryText().contains("call-ended"))
    }

    @Test
    fun `after the burst budget a probe 30 s later succeeds and fills the whole dead span`() {
        val fails = List(5) { OpenPlan.Fails }
        val h = LoopHarness(stopAtMs = 100_000, firstScript = Script.diesAt(10_000), opens = (fails + OpenPlan.Ok()).toMutableList())

        val d = h.run()

        assertEquals("5 burst attempts and one probe", 6, h.openCalls)
        val gap = openedAt(h, 6) - openedAt(h, 5)
        assertTrue("the probe came $gap ms after the last burst attempt", gap in 30_000L..31_100L)
        val t0 = h.first.lastGoodEndMs
        val expected = (openedAt(h, 6) - t0) * frameMs
        assertTrue("fill ${d.gapFrames} vs $expected", kotlin.math.abs(d.gapFrames - expected) <= 1_000 * frameMs)
        assertTrue(h.readFaultLines.single().contains("recoveredMs="))
    }

    @Test
    fun `a zero run shorter than the suspect limit that ends on the same record is filled less the ring, with no reopen`() {
        val h = LoopHarness(stopAtMs = 20_000, firstScript = Script.hole(10_000, 11_500, 0), opens = mutableListOf(OpenPlan.Ok()))

        val d = h.run()

        assertEquals("no reopen for a short zero run", 0, h.openCalls)
        val ringMs = 80L
        val expected = (1_500 - ringMs) * frameMs
        assertTrue("fill ${d.gapFrames} vs $expected", kotlin.math.abs(d.gapFrames - expected) <= 100 * frameMs)
        assertEquals("the same record is still the one that is read", 1, h.ports.size)
    }

    @Test
    fun `a zero run of 20 s gets one free reopen at the suspect limit and then the normal back-off`() {
        val h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.hole(10_000, 30_000, 0),
            opens = mutableListOf(OpenPlan.Fails, OpenPlan.Ok()),
        )

        val d = h.run()

        val t0 = h.first.lastGoodEndMs
        assertEquals(2, h.openCalls)
        assertTrue("the first open came ${openedAt(h, 1) - t0} ms into the run", openedAt(h, 1) - t0 in 2_000L..2_700L)
        val expected = (openedAt(h, 2) - t0) * frameMs
        assertTrue("fill ${d.gapFrames} vs $expected", kotlin.math.abs(d.gapFrames - expected) <= 1_000 * frameMs)
    }

    @Test
    fun `a stop during the back-off ends the loop at once with no open`() {
        lateinit var h: LoopHarness
        h = LoopHarness(
            stopAtMs = 60_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { now -> if (now >= 10_300) h.stopRequested = true; CallMode.IN_CALL },
        )

        h.run()

        assertEquals(0, h.openCalls)
        // The decision waits for a fresh read, so the stop can come first: the record is then released by the stop path, exactly once either way.
        assertEquals("the record is released once, by the loop or by the stop", 1, h.first.releases)
        assertTrue("the loop ended at once: ${h.clock.now}", h.clock.now <= 11_000)
    }

    @Test
    fun `an open that returns after the stop began is disposed, start is never called, and the audit id is released once`() {
        lateinit var h: LoopHarness
        h = LoopHarness(stopAtMs = 60_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()))
        h.duringOpen = { h.ending = true }
        val before = h.liveBefore

        h.run()

        assertEquals("an open was attempted: the call is up", 1, h.openCalls)
        assertEquals("start is never called on a record the stop already refused", 0, h.startCalls)
        assertEquals("the refused record is released once", 1, h.ports[1].releases)
        assertEquals("every audit id is back", before, CaptureAudit.liveCount())
    }

    @Test
    fun `a stop that takes the record between install and start leaves exactly one release and no second one by the reader`() {
        lateinit var h: LoopHarness
        h = LoopHarness(stopAtMs = 60_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()))
        h.betweenInstallAndStart = {
            h.slot.take()?.let { held -> h.ports.first { it === held.port }.stopAndRelease(); CaptureAudit.released(held.auditId) }
            h.stopRequested = true
        }
        val before = h.liveBefore

        h.run()

        assertEquals(1, h.startCalls)
        assertEquals("the stopper released it; the reader must not", 1, h.ports[1].releases)
        assertEquals(before, CaptureAudit.liveCount())
    }

    @Test
    fun `a stop that takes the dead record before the reader does ends the reader without a second release or an open`() {
        lateinit var h: LoopHarness
        var stolen = false
        h = LoopHarness(
            stopAtMs = 60_000, opens = mutableListOf(OpenPlan.Ok()),
            firstScript = { now ->
                if (now >= 10_000 && !stolen) {
                    stolen = true
                    h.slot.take()?.let { held -> (held.port as ScriptedPort).stopAndRelease(); CaptureAudit.released(held.auditId) }
                }
                if (now < 10_000) Script.GOOD else -6
            },
        )
        val before = h.liveBefore

        h.run()

        assertEquals(1, h.first.releases)
        assertEquals("the reader saw the record was taken: it is a stop, not a death to repair", 0, h.openCalls)
        assertEquals(before, CaptureAudit.liveCount())
    }

    @Test
    fun `a reopen that returns mono is converted to the first stereo shape`() {
        val h = LoopHarness(stopAtMs = 20_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok(channels = 1)))

        val d = h.run()

        assertEquals(2, h.ports.size)
        assertEquals("the mono record is read half a chunk, so widening fits the queue's chunk", 2048, h.ports[1].maxReadLen)
        val real = d.entries.filter { it.realFrames > 0 }
        assertTrue(real.isNotEmpty())
        assertTrue("every chunk is a whole stereo chunk: ${real.map { it.realFrames }.distinct()}", real.all { it.realFrames == 1024L })
    }

    @Test
    fun `a healthy call never reads the mode beyond the one read at the start, and a dead one reads it about once a second`() {
        val healthy = LoopHarness(stopAtMs = 60_000, firstScript = Script.healthy)
        healthy.run()
        assertTrue("healthy call mode reads: ${healthy.modeReads.size}", healthy.modeReads.size <= 1)

        val dead = LoopHarness(stopAtMs = 70_000, firstScript = Script.diesAt(10_000), opens = MutableList(8) { OpenPlan.Fails })
        dead.run()
        val n = dead.modeReads.count { it > 10_000 }
        assertTrue("dead call mode reads: $n", n in 20..140)
    }

    @Test
    fun `IN_CALL seen then IN_COMMUNICATION at a tail death without a composite does not open`() {
        val h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.diesAt(22_000), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 10_000) CallMode.IN_CALL else CallMode.IN_COMMUNICATION },
        )

        val d = h.run()

        assertEquals("the record is kept: IN_COMMUNICATION without a composite is not a call this app may reopen in", 0, h.releasesWhenLoopEnded[1])
        assertEquals(0, h.openCalls)
        assertEquals(0L, d.gapFrames)
    }

    @Test
    fun `RINGTONE then IN_CALL with a death in the first second still reopens`() {
        val h = LoopHarness(
            stopAtMs = 20_000, firstScript = Script.diesAt(800), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 1_000) CallMode.RINGTONE else CallMode.IN_CALL },
        )

        h.run()

        assertEquals("a ring is 'not yet', not 'ended'", 1, h.openCalls)
    }

    @Test
    fun `a reopen that never works makes about 36 opens in an hour and none after hang-up`() {
        val hour = 40_000L + 3_600_000L
        val h = LoopHarness(stopAtMs = hour, firstScript = Script.diesAt(40_000), opens = MutableList(200) { OpenPlan.Fails })
        h.run()
        assertTrue("opens in an hour: ${h.openCalls}", h.openCalls in 35..37)

        val h2 = LoopHarness(
            stopAtMs = hour, firstScript = Script.diesAt(40_000), opens = MutableList(200) { OpenPlan.Fails },
            modeAt = { if (it < 1_000_000) CallMode.IN_CALL else CallMode.NORMAL },
        )
        h2.run()
        val late = h2.events.filter { it.startsWith("open#") }.map { it.substringAfter('@').toLong() }.count { it > 1_001_000 }
        assertEquals("no open after hang-up", 0, late)
        assertFalse(h2.openCalls == 0)
    }

    @Test
    fun `a composite capture's dead span leaves as gaps, never as zero chunks, and the frame total is exact`() {
        lateinit var h: LoopHarness
        val composite = CallComposite(48_000, 0, { h.clock.now }, null, delayMs = 0L)
        val driver = CompositeDriver(composite, 48_000) { h.clock.now * 1_000_000L }
        h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Fails, OpenPlan.Fails, OpenPlan.Fails, OpenPlan.Ok()),
            driver = driver, modeAt = { CallMode.IN_CALL },
        )

        val d = h.run()

        assertEquals("a long gap must not overflow the queue as chunks", 0L, h.queue.droppedChunks)
        assertTrue("the dead time is a gap, not literal zero chunks", h.queue.gapFrames(CaptureChunkQueue.GapKind.COMPOSITE) > 0L)
        val t0 = h.first.lastGoodEndMs
        val t1 = h.events.first { it.startsWith("open#4") }.substringAfter('@').toLong()
        val real = h.ports.sumOf { it.goodReads * 1024L }
        val leftover = (h.ports[1].goodReads * 1024L) % 960L // the last partial slot never leaves
        assertEquals("every frame read plus every dead frame, the padded slot counted once", real + (t1 - t0) * 48L, d.totalFrames + leftover)
    }

    private fun compositeHarness(stopAtMs: Long, first: ReadScript, opens: MutableList<OpenPlan>, managedAt: ((Long) -> Boolean?)? = null, modeAt: (Long) -> Int?): LoopHarness {
        lateinit var h: LoopHarness
        val composite = CallComposite(48_000, 0, { h.clock.now }, null, delayMs = 0L)
        val driver = CompositeDriver(composite, 48_000) { h.clock.now * 1_000_000L }
        h = LoopHarness(stopAtMs = stopAtMs, firstScript = first, opens = opens, driver = driver, modeAt = modeAt, managedAt = managedAt)
        return h
    }

    @Test
    fun `a composite session reads the mode once a second for the whole call`() {
        val h = compositeHarness(30_000, Script.healthy, mutableListOf()) { CallMode.IN_CALL }

        h.run()

        assertTrue("mode reads over 30 s: ${h.modeReads.size}", h.modeReads.size in 28..34)
    }

    @Test
    fun `with a composite a hang-up seen while healthy ends the call, so a VoIP IN_COMMUNICATION at a tail death never reopens`() {
        val h = compositeHarness(40_000, Script.diesAt(12_000), mutableListOf(OpenPlan.Ok()), managedAt = { it < 5_000 }) { now ->
            when { now < 5_000 -> CallMode.IN_CALL; now < 11_000 -> CallMode.NORMAL; else -> CallMode.IN_COMMUNICATION }
        }

        val d = h.run()

        assertEquals(1, h.releasesWhenLoopEnded[1])
        assertEquals(0, h.openCalls)
        assertEquals(0L, d.gapFrames)
    }

    @Test
    fun `with a composite IN_COMMUNICATION after IN_CALL, read every second, still reopens (the Wi-Fi call)`() {
        val h = compositeHarness(40_000, Script.diesAt(20_000), mutableListOf(OpenPlan.Ok())) { now -> if (now < 3_000) CallMode.IN_CALL else CallMode.IN_COMMUNICATION }

        h.run()

        assertEquals(1, h.openCalls)
    }

    // ---- round 2 (BabApps #569/#571 review): the gate is asked BEFORE the dead record is let go ----

    @Test
    fun `OTHER_MODE at a death keeps the old record and keeps reading it gently, with one capture and a line that says so`() {
        val h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.diesAt(22_000), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 10_000) CallMode.IN_CALL else CallMode.IN_COMMUNICATION },
        )

        h.run()

        assertEquals("kept", 0, h.releasesWhenLoopEnded[1])
        assertEquals(0, h.openCalls)
        assertTrue("read gently, not spun: ${h.first.deadReads}", h.first.deadReads in 100..3_000)
        val text = h.recoveryText()
        assertTrue(text, text.contains("direct hold") && text.contains("mode-refused(mode=3)") && text.contains("kept"))
    }

    @Test
    fun `a record kept at a death that comes back by itself is an unrecovered run, never a recovered one`() {
        val h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.hole(22_000, 25_000, -6),
            modeAt = { if (it < 10_000) CallMode.IN_CALL else CallMode.IN_COMMUNICATION },
        )

        h.run()

        val line = h.readFaultLines.single()
        assertTrue(line, !line.contains("recoveredMs=") && Regex("longestRunMs=(2[5-9]\\d\\d|3[01]\\d\\d)").containsMatchIn(line))
    }

    @Test
    fun `an unreadable mode at a death keeps the record, and a mode that turns readable lets the reopen happen`() {
        val h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 1_000) CallMode.IN_CALL else if (it < 13_000) null else CallMode.IN_CALL },
        )

        h.run()

        assertEquals(1, h.openCalls)
        assertTrue("opened at ${openedAt(h, 1)}", openedAt(h, 1) >= 13_000)
        assertTrue("the old record went only once the reopen was allowed, not at the death: ${h.disposedAt}", (h.disposedAt[1] ?: 0L) >= 13_000)
    }

    @Test
    fun `NOT_YET at a death releases the record and waits, then reopens when IN_CALL arrives`() {
        val h = LoopHarness(
            stopAtMs = 30_000, firstScript = Script.diesAt(800), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 6_000) CallMode.RINGTONE else CallMode.IN_CALL },
        )

        h.run()

        assertEquals(1, h.openCalls)
        assertTrue(openedAt(h, 1) >= 6_000)
        assertEquals("released at the death, before the wait", 1, h.releasesWhenLoopEnded[1])
    }

    @Test
    fun `ENDED at a death releases the record, opens nothing and fills nothing`() {
        val h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.diesAt(22_000), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 20_000) CallMode.IN_CALL else CallMode.NORMAL },
        )

        val d = h.run()

        assertEquals(1, h.releasesWhenLoopEnded[1])
        assertEquals(0, h.openCalls)
        assertEquals(0L, d.gapFrames)
    }

    // ---- a record that opens but never gives audio ----

    @Test
    fun `a reopened record that only ever reads zeros costs the normal schedule, not an open every two seconds`() {
        val hour = 10_000L + 3_600_000L
        val h = LoopHarness(stopAtMs = hour, firstScript = Script.diesAt(10_000), opens = MutableList(4_000) { OpenPlan.Ok(script = { 0 }) })

        h.run()

        assertTrue("opens in an hour: ${h.openCalls}", h.openCalls in 30..45)
    }

    @Test
    fun `the free zero-run reopen is given again only after real audio, so a ring that is not a call does not use it up`() {
        val h = LoopHarness(
            stopAtMs = 30_000, firstScript = { 0 }, opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 6_000) CallMode.RINGTONE else CallMode.IN_CALL },
        )

        h.run()

        assertEquals("the look at the zero run was not spent while the phone only rang", 1, h.openCalls)
        assertTrue("opened at ${openedAt(h, 1)}", openedAt(h, 1) in 6_000L..6_500L)
    }

    @Test
    fun `real audio from the new record gives the next zero run its free reopen again only after 30 s of it`() {
        var t0 = -1L
        val second: ReadScript = { now -> if (t0 < 0L) t0 = now; if (now - t0 < 31_000L) Script.GOOD else 0 }
        val h = LoopHarness(
            stopAtMs = 80_000, firstScript = Script.hole(10_000, 90_000, 0),
            opens = mutableListOf(OpenPlan.Ok(script = second), OpenPlan.Ok()),
        )

        h.run()

        assertEquals(2, h.openCalls)
        val sinceZeros = openedAt(h, 2) - (openedAt(h, 1) + 31_000L)
        assertTrue("the second look came $sinceZeros ms into its zero run", sinceZeros in 2_000L..2_700L)
    }

    // ---- a zero run the gate refused, and a run on the same record that could not be filled ----

    @Test
    fun `a zero run the gate refuses is said once and never reopens`() {
        val h = LoopHarness(
            stopAtMs = 30_000, firstScript = Script.hole(10_000, 30_000, 0), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 5_000) CallMode.IN_CALL else CallMode.IN_COMMUNICATION },
        )

        h.run()

        assertEquals(0, h.openCalls)
        val text = h.recoveryText()
        assertTrue(text, text.contains("direct hold") && text.contains("kind=zero"))
    }

    @Test
    fun `a run on the same record that the gate would not let us fill is unrecovered and says so`() {
        val h = LoopHarness(
            stopAtMs = 30_000, firstScript = Script.hole(10_000, 11_500, 0),
            modeAt = { if (it < 5_000) CallMode.IN_CALL else CallMode.IN_COMMUNICATION },
        )

        val d = h.run()

        assertEquals("nothing is written for time the call may not own", 0L, d.gapFrames)
        assertTrue("never claimed as recovered: ${h.readFaultLines}", h.readFaultLines.none { it.contains("recoveredMs=") })
        val text = h.recoveryText()
        assertTrue(text, text.contains("direct short gap") && text.contains("unfilled"))
    }

    @Test
    fun `a port that reports a ring of 0 frames still gets the loop's tolerance floor`() {
        val h = LoopHarness(stopAtMs = 20_000, firstScript = Script.hole(10_000, 10_060, 0), firstRing = 0)

        val d = h.run()

        assertEquals("a 60 ms zero run is inside the 100 ms floor: no fill", 0L, d.gapFrames)
    }

    @Test
    fun `a gap on the same record of a composite session is pushed after the padded slot, so none of the audio read before it is left behind`() {
        var readsBefore = 0L
        val hole = Script.hole(10_000, 12_000, 0)
        val h = compositeHarness(30_000, { now -> hole(now).also { if (now < 10_000 && it > 0) readsBefore++ } }, mutableListOf()) { CallMode.IN_CALL }

        val d = h.run()

        val beforeGap = d.entries.takeWhile { it.gapBefore == 0L }.sumOf { it.realFrames }
        assertTrue("some gap was written", d.gapFrames > 0L)
        assertTrue("the padded slot left before the gap: $beforeGap frames out, ${readsBefore * 1024} read", beforeGap >= readsBefore * 1024)
        assertEquals("slots are whole", 0L, beforeGap % 960L)
    }

    @Test
    fun `T31 (loop level) a kept record is read every 20 ms for the first second and every 250 ms after, not in a spin`() {
        val h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.diesAt(22_000), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 10_000) CallMode.IN_CALL else CallMode.IN_COMMUNICATION },
        )
        val wrapped = h.first
        h.run()

        assertEquals("kept", 0, h.releasesWhenLoopEnded[1])
        // About 50 reads in the first second of the run, then 4 a second for the remaining 17 s: well under what 20 ms parks would give (850 more).
        assertTrue("dead reads: ${wrapped.deadReads}", wrapped.deadReads in 100..220)
    }

    @Test
    fun `T19 a release that reports or throws an error is one plain line with its class and where`() {
        val reported = LoopHarness(stopAtMs = 20_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()))
        reported.releaseFailure = IllegalStateException("x")
        reported.run()
        assertTrue(reported.recoveryText(), reported.recoveryText().contains("direct release failed=IllegalStateException where=dead"))
        assertEquals("the reopen still happened", 1, reported.openCalls)

        val thrown = LoopHarness(stopAtMs = 20_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()))
        thrown.releaseFailure = java.io.IOException("x")
        thrown.releaseThrows = true
        thrown.run()
        assertTrue(thrown.recoveryText(), thrown.recoveryText().contains("direct release failed=IOException where=dead"))

        val clean = LoopHarness(stopAtMs = 20_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()))
        clean.run()
        assertFalse(clean.recoveryText().contains("direct release failed"))
    }

}
