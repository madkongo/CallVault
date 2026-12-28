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
 * BabApps #569 r4, design §8: the production [DirectReadLoop] with the production [DirectModeWatch] (manual clock: the harness steps it whenever
 * the loop looks at the time or parks, as its own thread would have) over a scripted record, mode and witness. T1 to T4, T8 to T10, T12 to T15, T21, T22.
 */
class DirectReadLoopWatchTest {
    private val frameMs = 48L

    private fun openedAt(h: LoopHarness, n: Int): Long = Regex("open#$n@(\\d+)").find(h.events.joinToString())!!.groupValues[1].toLong()

    private fun compositeHarness(stopAtMs: Long, first: ReadScript, opens: MutableList<OpenPlan>, modeAt: (Long) -> Int?, managedAt: ((Long) -> Boolean?)? = null, foreignAt: (Long) -> Boolean? = { false }): LoopHarness {
        lateinit var h: LoopHarness
        val composite = CallComposite(48_000, 0, { h.clock.now }, null, delayMs = 0L)
        val driver = CompositeDriver(composite, 48_000) { h.clock.now * 1_000_000L }
        h = LoopHarness(stopAtMs = stopAtMs, firstScript = first, opens = opens, driver = driver, modeAt = modeAt, managedAt = managedAt, foreignAt = foreignAt)
        return h
    }

    @Test
    fun `T1 a zero run of 1_2 s on a session with no encode-side help is filled less the ring, with no hold`() {
        val h = LoopHarness(stopAtMs = 20_000, firstScript = Script.hole(10_000, 11_200, 0))

        val d = h.run()

        val text = h.recoveryText()
        val m = Regex("direct short gap#1=at=\\d+ lostMs=(\\d+) filledMs=(\\d+) same-record").find(text)
        assertTrue(text, m != null)
        val lost = m!!.groupValues[1].toLong()
        val filled = m.groupValues[2].toLong()
        assertTrue("lost $lost", lost in 1_200L..1_260L)
        assertEquals("filled is the run less the 100 ms floor of the ring", lost - 100L, filled)
        assertFalse(text, text.contains("direct hold"))
        assertTrue("the gap is in the stream: ${d.gapFrames}", kotlin.math.abs(d.gapFrames - filled * frameMs) <= 2 * frameMs)
    }

    @Test
    fun `T2 an error death with the call up writes no hold line at any step, and recovers`() {
        val h = LoopHarness(stopAtMs = 20_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()))

        h.run()

        val text = h.recoveryText()
        assertFalse("a pending answer writes no line: $text", text.contains("direct hold"))
        assertTrue(text, Regex("direct reopen#1=attempts=\\d/5 last=ok outcome=recovered").containsMatchIn(text))
        assertEquals(1, h.openCalls)
    }

    @Test
    fun `T3 a hang-up seen as NORMAL with Telecom saying no call ends the session, with no reads while the call was plainly up and no open after`() {
        val h = LoopHarness(
            stopAtMs = 90_000, firstScript = Script.diesAt(62_000), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 8_000) CallMode.RINGTONE else if (it < 60_000) CallMode.IN_CALL else CallMode.NORMAL },
            managedAt = { it < 60_000 },
        )

        h.run()

        assertEquals("no open after hang-up", 0, h.openCalls)
        assertEquals("the record was released at the death", 1, h.releasesWhenLoopEnded[1])
        assertTrue("no reads between IN_CALL and the death: ${h.modeReads.filter { it in 8_200..61_900 }}", h.modeReads.none { it in 8_200..61_900 })
        val text = h.recoveryText()
        assertTrue(text, text.contains("call-ended") && text.contains("outcome=ended"))
    }

    @Test
    fun `T3b a mode that never reaches IN_CALL is read for two minutes and then no more`() {
        val h = LoopHarness(stopAtMs = 200_000, firstScript = Script.healthy, modeAt = { CallMode.RINGTONE })

        h.run()

        assertTrue("reads: ${h.modeReads.size}", h.modeReads.size in 50..62)
        assertTrue("the window ended: ${h.modeReads.maxOrNull()}", (h.modeReads.maxOrNull() ?: 0L) <= 123_000L)
    }

    @Test
    fun `T4 a composite session reopens in IN_COMMUNICATION after IN_CALL with nothing else driving the watch, no encoder at all`() {
        val h = compositeHarness(40_000, Script.diesAt(20_000), mutableListOf(OpenPlan.Ok()), { if (it < 3_000) CallMode.IN_CALL else CallMode.IN_COMMUNICATION })

        h.run()

        assertEquals(1, h.openCalls)
    }

    @Test
    fun `T8 a flicker of two NORMAL reads with Telecom still holding the call is not an ending, and the span is filled`() {
        val h = LoopHarness(
            stopAtMs = 30_000, firstScript = Script.diesAt(10_050), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it in 10_000..12_100) CallMode.NORMAL else CallMode.IN_CALL },
            managedAt = { true },
        )

        val d = h.run()

        assertEquals("reopened after IN_CALL came back", 1, h.openCalls)
        assertTrue("opened at ${openedAt(h, 1)}", openedAt(h, 1) >= 12_100)
        val expected = (openedAt(h, 1) - h.first.lastGoodEndMs) * frameMs
        assertTrue("the span is filled: ${d.gapFrames} vs $expected", kotlin.math.abs(d.gapFrames - expected) <= 1_500 * frameMs)
    }

    @Test
    fun `T8b a flicker of NORMAL reads that Telecom does not call managed, shorter than the confirm window, is ending and never ended`() {
        // The run stops inside the flicker, while the reopen line still says why the gate waits (it is rewritten once a record is back).
        val h = LoopHarness(
            stopAtMs = 11_000, firstScript = Script.diesAt(10_050), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it in 10_000..11_500) CallMode.NORMAL else CallMode.IN_CALL },
            managedAt = { it !in 10_000..11_500 },
        )

        h.run()

        val text = h.recoveryText()
        assertEquals(text, 0, h.openCalls)
        assertTrue(text, text.contains("last=gate(call-ending") && text.contains("outcome=waiting"))
        assertFalse("the call was never confirmed ended: $text", text.contains("call-ended") || text.contains("outcome=ended"))
    }

    @Test
    fun `T9 NORMAL with an unreadable witness is an ending, and IN_CALL afterwards is a new or unknown call, the span is not filled and is counted lost`() {
        val h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.diesAt(10_050), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it in 10_000..24_999) CallMode.NORMAL else CallMode.IN_CALL },
            managedAt = { if (it in 10_000..24_999) null else true },
        )

        val d = h.run()

        assertEquals(1, h.openCalls)
        assertTrue("opened at ${openedAt(h, 1)}", openedAt(h, 1) >= 25_000)
        val text = h.recoveryText()
        assertTrue(text, text.contains("new-call=unknown"))
        val skippedFrames = 14_000L * frameMs
        val whole = (openedAt(h, 1) - h.first.lastGoodEndMs) * frameMs
        assertTrue("the paused span is not filled: ${d.gapFrames} of $whole", d.gapFrames < whole - skippedFrames)
        val lost = Regex("lostMs=(\\d+)").find(h.readFaultLines.single())!!.groupValues[1].toLong()
        assertTrue("the skipped time is counted lost: $lost", lost in 14_000L..16_000L)
    }

    @Test
    fun `T10 after the hang-up nothing opens, however long the loop goes on`() {
        val h = LoopHarness(
            stopAtMs = 3_700_000, firstScript = Script.diesAt(61_000), opens = MutableList(200) { OpenPlan.Fails },
            modeAt = { if (it < 60_000) CallMode.IN_CALL else CallMode.NORMAL },
        )

        h.run()

        assertEquals(0, h.openCalls)
    }

    private fun flicker(managedAt: (Long) -> Boolean?, foreignAt: (Long) -> Boolean? = { false }) = compositeHarness(
        stopAtMs = 40_000, first = Script.diesAt(16_000), opens = mutableListOf(OpenPlan.Ok()),
        modeAt = { if (it < 3_000) CallMode.IN_CALL else if (it in 10_000..14_999) CallMode.NORMAL else CallMode.IN_COMMUNICATION },
        managedAt = managedAt, foreignAt = foreignAt,
    )

    @Test
    fun `T12 a flicker with Telecom holding the call keeps the continuity, there is no ending, and the reopen happens`() {
        var probes = 0
        val h = flicker({ true }, { probes++; false })
        h.run()
        assertEquals(1, h.openCalls)
        assertEquals("both lists before release and before open, no periodic probes", 4, probes)
    }

    @Test
    fun `T13 a flicker sample where Telecom says no call breaks the continuity, and the record is kept`() {
        val h = flicker({ it < 12_000 })
        h.run()
        assertEquals(0, h.openCalls)
        assertEquals(0, h.releasesWhenLoopEnded[1])
        assertTrue(h.recoveryText(), h.recoveryText().contains("mode-refused(mode=3)"))
    }

    @Test
    fun `T14 a flicker sample where Telecom cannot be read breaks the continuity too, and the record is kept`() {
        val h = flicker({ if (it < 12_000) true else null })
        h.run()
        assertEquals(0, h.openCalls)
        assertEquals(0, h.releasesWhenLoopEnded[1])
    }

    @Test
    fun `T15 managed true but another app recording the call is a refusal, said once in the witness line`() {
        // One flicker sample says no call (the continuity breaks); after it Telecom is clear again, but another app is recording.
        val broken = compositeHarness(
            stopAtMs = 40_000, first = Script.diesAt(16_000), opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 3_000) CallMode.IN_CALL else if (it in 10_000..14_999) CallMode.NORMAL else CallMode.IN_COMMUNICATION },
            managedAt = { if (it in 12_000..12_999) false else true }, foreignAt = { it >= 13_000 },
        )
        broken.run()
        assertEquals(0, broken.openCalls)
        val text = broken.recoveryText()
        assertTrue(text, text.contains("witness-refused(foreign)"))
        assertTrue(text, Regex("direct witness=.*refusals=[1-9]").containsMatchIn(text))
    }

    @Test
    fun `T21 a mode read of two seconds, every read, still lets a death reopen and says slow, never timeout`() {
        val h = LoopHarness(
            stopAtMs = 40_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()),
            modeReadMs = { 2_000L },
        )

        h.run()

        assertEquals(h.recoveryText(), 1, h.openCalls)
        val text = h.recoveryText()
        assertTrue(text, Regex("direct mode=read=slow state=\\w[\\w-]* count=\\d+ slowestMs=2000").containsMatchIn(text))
        assertFalse(text, text.contains("read=timeout"))
    }

    @Test
    fun `T22 a mode read of five seconds, every read, is too stale for a pre-open, so no reopen, and the line says timeout`() {
        // Each park of this harness lets the watch start a 5 s read, so the loop needs room: at 40 s the stop came before the first pre-open had
        // its answer, and T22 passed on the clock, not on the limit (M22 survived round 4).
        val h = LoopHarness(
            stopAtMs = 120_000, firstScript = Script.diesAt(10_000), opens = mutableListOf(OpenPlan.Ok()),
            modeReadMs = { 5_000L },
        )

        h.run()

        assertEquals(h.recoveryText(), 0, h.openCalls)
        assertTrue("a pre-open was reached and refused on its limit: ${h.recoveryText()}", h.recoveryText().contains("gate(mode-unreadable(timeout))"))
        // A read cannot be seen in flight in this single-threaded harness (it is one atomic step), so the word is slow or timeout; the in-flight timeout is the real-thread tests'.
        val text = h.recoveryText()
        assertTrue(text, text.contains("slowestMs=5000") && (text.contains("read=timeout") || text.contains("read=slow")))
    }

    /** A record that reads real audio for [audioMs] of its own time and zeros after that (the first read starts its clock). */
    private fun audioThenZeros(audioMs: Long): ReadScript {
        var t0 = -1L
        return { now -> if (t0 < 0L) t0 = now; if (now - t0 < audioMs) Script.GOOD else 0 }
    }

    @Test
    fun `T6 a record kept for 30 s of wall time that delivered one chunk is not a healthy segment, so the first wait is 400 ms and not 0`() {
        val h = LoopHarness(
            stopAtMs = 60_000, firstScript = { now -> if (now < 5) Script.GOOD else -6 }, opens = mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 30_000) CallMode.IN_COMMUNICATION else CallMode.IN_CALL },
        )

        h.run()

        assertEquals(1, h.openCalls)
        val released = h.disposedAt.getValue(1)
        assertTrue("released at $released", released >= 30_000)
        assertTrue("the open came ${openedAt(h, 1) - released} ms after the release", openedAt(h, 1) - released >= 400)
    }

    @Test
    fun `T6b one chunk and then zeros for an hour costs about 36 opens, and the free look is used once`() {
        val hour = 3_600_000L
        val h = LoopHarness(
            stopAtMs = hour, firstScript = audioThenZeros(21L), opens = MutableList(400) { OpenPlan.Ok(script = audioThenZeros(21L)) },
        )

        h.run()

        assertTrue("opens in an hour: ${h.openCalls}", h.openCalls in 34..40)
        val text = h.recoveryText()
        assertEquals("free=yes only once: $text", 1, Regex("free=yes").findAll(text).count())
    }

    @Test
    fun `T7 30 s of audio and then zeros, again and again, gets one free look per cycle and stays under 113 opens an hour`() {
        val hour = 3_600_000L
        val h = LoopHarness(
            stopAtMs = hour, firstScript = audioThenZeros(30_000L), opens = MutableList(400) { OpenPlan.Ok(script = audioThenZeros(30_000L)) },
        )

        h.run()

        assertTrue("opens in an hour: ${h.openCalls}", h.openCalls in 100..113)
        assertTrue("every record was released before the next open: ${h.events.take(8)}", h.events.indexOf("dispose#1") < h.events.indexOfFirst { it.startsWith("open#1") })
        // 30 s of audio re-arms the free look, so each of the first incidents the log keeps took one (a look that never came back would say free=no from the second on).
        val text = h.recoveryText()
        for (n in 1..3) assertTrue("incident $n took the free look: $text", Regex("direct death#$n=[^;]*free=yes").containsMatchIn(text))
    }

    private fun realFrames(h: LoopHarness) = h.ports.sumOf { it.goodReads * 1024L }

    @Test
    fun `composite RESUME a decided gap is written before the audio that waited, and the output is exactly the audio plus the gap`() {
        val h = compositeHarness(30_000, Script.hole(10_000, 11_500, 0), mutableListOf(), { CallMode.IN_CALL })

        val d = h.run()

        val lost = Regex("lostMs=(\\d+) filledMs=(\\d+) same-record").find(h.recoveryText())!!
        val filledFrames = lost.groupValues[2].toLong() * frameMs
        assertTrue("a gap was written: ${d.gapFrames}", d.gapFrames > 0L)
        assertTrue("the gap is the decided frames less at most one padded slot: ${d.gapFrames} vs $filledFrames", d.gapFrames in (filledFrames - 960L)..filledFrames)
        assertTrue("every audio frame is there, once: total ${d.totalFrames}, audio ${realFrames(h)}, gap ${d.gapFrames}", kotlin.math.abs(d.totalFrames - (realFrames(h) + d.gapFrames)) <= 2 * 960L)
        val beforeGap = d.entries.takeWhile { it.gapBefore == 0L }.sumOf { it.realFrames }
        assertEquals("slots are whole before the gap", 0L, beforeGap % 960L)
    }

    @Test
    fun `composite RESUME a gap that the gate refuses (the call is ending) still delivers every chunk that waited, in order, and writes no silence`() {
        val h = compositeHarness(30_000, Script.hole(10_000, 11_500, 0), mutableListOf(), { if (it < 5_000) CallMode.IN_CALL else CallMode.NORMAL }, managedAt = { it < 5_000 })

        val d = h.run()

        assertEquals("nothing was written for an undecided gap", 0L, d.gapFrames)
        assertTrue("every audio frame is there, once: total ${d.totalFrames}, audio ${realFrames(h)}", kotlin.math.abs(d.totalFrames - realFrames(h)) <= 2 * 960L)
        val text = h.recoveryText()
        assertTrue(text, text.contains("outcome=unfilled"))
    }

    @Test fun competingVoice() {
        for (normal in listOf(false, true)) {
            for ((recorder, player) in listOf(true to false, false to true, null to false, false to null, false to false)) {
                val h = compositeHarness(12000, Script.diesAt(6000), mutableListOf(OpenPlan.Ok()),
                    modeAt = { if (it < 2000) 2 else if (normal && it < 4000) 0 else 3 },
                    managedAt = { true }, foreignAt = { recorder })
                h.playerAt = { player }
                h.run()
                val expected = if (recorder == false && player == false) 1 else 0
                assertEquals(h.recoveryText(), expected, h.openCalls)
                assertEquals(expected, h.startCalls)
                assertEquals(expected, h.releasesWhenLoopEnded[1])
            }
        }
    }

    @Test fun competingVoiceAfterRelease() {
        lateinit var h: LoopHarness
        h = compositeHarness(12000, Script.diesAt(6000, 0), mutableListOf(OpenPlan.Ok()),
            modeAt = { if (it < 2000) 2 else 3 }, managedAt = { true }, foreignAt = { h.first.releases > 0 })
        h.playerAt = { false }
        h.run()
        assertEquals(1, h.releasesWhenLoopEnded[1])
        assertEquals(h.recoveryText(), 0, h.openCalls)
        assertEquals(0, h.startCalls)
        assertTrue(h.recoveryText(), "witness-refused(foreign)" in h.recoveryText())
    }
}
