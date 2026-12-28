/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadFaultFactsTest {
    @Test fun sessionOnly() {
        val history = CaptureRecoveryLog.MARKER + "lostMs=10000 filledMs=9900 same-record\nreadErrors=4 longestRunMs=45000 lostMs=45000 unreturnedMs=45000"
        val current = "readErrors=12 longestRunMs=0 recoveredMs=10000 unreturnedMs=0\ndirect gaps: filledMs=10000"
        assertEquals(0L, ReadFaultFacts.verdictMs(current + history))
        assertEquals(0L, ReadFaultFacts.verdictMs("clean" + history))
        // Keep the ten seconds contiguous for T42. This gate releases the whole marker at stop.
        val hole = listOf(20000L..30079L)
        val r = RunTimeline().record(hole, stop = 40080, mode = { 0 })
        assertEquals(400, r.track.windows)
        assertEquals(100, r.windows)
        r.gap(10, ReadFaultFacts.verdictMs(current + history))

        // Original fixture. The two edges can each claim a majority of a different 100 ms window.
        val split = RunTimeline().record(hole, stop = 40000, mode = { if (it in 20000..30500) 7 else 2 })
        assertTrue(split.log, "held-back marked=140" in split.log)
        assertEquals(10000L, ReadFaultFacts.of(split.h.readFaultLines.single()).lostMs)
        assertEquals(100L, split.track.windows.toLong() - split.frames / 4800)
        assertEquals(101, split.windows)
        split.gap(11)
    }

    @Test fun roundTrip() {
        val t = ReadFaultTally(sumLost = true)
        assertEquals(ReadFaultFacts(0, 0, 0, false), ReadFaultFacts.of(t.summary()))
        t.onRead(-5, 0L)
        assertEquals(ReadFaultFacts(0, 0, 0, true), ReadFaultFacts.of(t.summary()))
        t.closeRunRecovered(2000)
        assertEquals(0L, ReadFaultFacts.verdictMs(t.summary()))
        t.onRead(-6, 3000)
        t.noteNoAudio(3900)
        t.onRead(4096, 4000)
        assertEquals(ReadFaultFacts(900, 900, 0, true), ReadFaultFacts.of(t.summary()))
        t.onRead(-6, 5000)
        t.closeOpenRunAsLost(8000, 1600)
        assertTrue(t.summary()!!.endsWith(" lostMs=2500 unreturnedMs=1600"))
        assertEquals(ReadFaultFacts(3000, 2500, 1600, true), ReadFaultFacts.of(t.summary()))
    }

    @Test fun exactKeysAndOldRecorders() {
        val old = "readErrors=3 firstCode=-5(code -5) longestRun=3 longestRunMs=900"
        assertEquals(900L, ReadFaultFacts.verdictMs(old))
        assertEquals(900L, ReadFaultFacts.verdictMs("$old xunreturnedMs=0"))
        assertEquals(0L, ReadFaultFacts.verdictMs("$old unreturnedMs=0 x= y=abc"))
        assertEquals(0L, ReadFaultFacts.verdictMs("$old unreturnedMs=invalid"))
        assertEquals(0L, ReadFaultFacts.verdictMs("prefix $old"))
        assertEquals(0L, ReadFaultFacts.verdictMs(null))
    }

    @Test fun appCallSession() {
        val line = VoipReadFaults.line(-1, 0, 35000)!!
        assertEquals(0L, ReadFaultFacts.voipMs("clean" + CaptureRecoveryLog.MARKER + line))
        assertEquals(35000L, ReadFaultFacts.voipMs(line))
        assertEquals(35000L, ReadFaultFacts.verdictMs("readErrors=1 unreturnedMs=10000\n$line"))
    }

    @Test fun threeReturns() {
        val holes = listOf(20000L..31979L, 50000L..61979L, 80000L..91979L)
        val r = RunTimeline().record(holes, stop = 120000, mode = { if (holes.any { span -> it in span.first..(span.last + 500L) }) 3 else 2 }, managed = { null })
        val line = r.h.readFaultLines.single()
        assertEquals(line, 0L, ReadFaultFacts.verdictMs(line))
        assertEquals(line, 35700L, ReadFaultFacts.of(line).lostMs)
        r.gap(36)
    }

    @Test fun clippedTail() {
        for (duration in listOf(9900L, 10000L)) {
            val stop = 50000L + duration
            val r = tail(50000, stop, 7, true)
            val ms = ReadFaultFacts.verdictMs(r.h.readFaultLines.single())
            assertEquals(r.log, duration, ms)
            assertEquals(r.log, duration / 100, r.windows.toLong())
            assertEquals(500, r.track.windows - r.windows)
            if (duration < 10000) r.gap(10, ms)
            else assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT, "read faults"), r.outcome(ms))

            val ended = tail(50000, stop, 0, false)
            val endedMs = ReadFaultFacts.verdictMs(ended.h.readFaultLines.single())
            assertEquals(ended.log, 0L, endedMs)
            assertEquals(0, ended.windows)
            assertEquals(CallOutcome.Verified, ended.outcome(endedMs))
            assertEquals(0, ended.h.openCalls)
        }
        for (r in listOf(tail(20000, 60000, 7, true), tail(25000, 60000, 3, null))) {
            val ms = ReadFaultFacts.verdictMs(r.h.readFaultLines.single())
            assertTrue(r.log, ms >= 30000)
            assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT, "read faults"), r.outcome(ms))
        }
    }

    private fun tail(at: Long, stop: Long, mode: Int?, managed: Boolean?) = RunTimeline().record(
        listOf(at..stop), stop = stop, mode = { if (it < at) 2 else mode }, managed = { managed }, code = -6,
    )
}
