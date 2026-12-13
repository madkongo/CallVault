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
 * BabApps #569, design §2.8: a run of failed reads that the capture came back from (a reopen, a probe, audio resuming on the
 * same record) is recovered time, and only the run that never came back counts as `longestRunMs`, the number the verdict judges.
 */
class ReadFaultTallyRecoveryTest {

    @Test
    fun `a recovered 10 s run then an unrecovered 2_4 s tail leaves longestRunMs at the tail`() {
        val t = ReadFaultTally()
        t.onRead(-6, 0L)
        t.noteNoAudio(10_000L)
        t.closeRunRecovered(10_000L)
        t.onRead(4096, 10_020L)
        t.onRead(-6, 30_000L)
        t.noteNoAudio(32_400L)

        val line = t.summary()!!

        assertTrue(line, line.contains("longestRunMs=2400"))
        assertTrue(line, line.endsWith(" recoveredMs=10000 unreturnedMs=0"))
        assertEquals(2_400L, ReadFaultFacts.of(line).longestRunMs)
    }

    @Test
    fun `a recovered run alone is not an unrecovered run`() {
        val t = ReadFaultTally()
        t.onRead(-6, 1_000L)
        t.noteNoAudio(3_400L)
        t.closeRunRecovered(3_400L)

        val line = t.summary()!!

        assertTrue(line, line.contains("longestRunMs=0"))
        assertTrue(line, line.contains("recoveredMs=2400"))
        assertEquals(0L, ReadFaultFacts.of(line).longestRunMs)
    }

    @Test
    fun `a caller that never closes a run as recovered keeps the old meaning, the longest stretch counts`() {
        val t = ReadFaultTally()
        t.onRead(-6, 0L)
        t.onRead(-6, 5_000L)
        t.onRead(4096, 5_010L)
        t.onRead(-6, 9_000L)

        val line = t.summary()!!

        assertTrue(line, line.contains("longestRunMs=5000"))
        assertFalse(line, line.contains("recoveredMs"))
    }

    @Test
    fun `an open run at the summary counts to the last time it was extended`() {
        val t = ReadFaultTally()
        t.onRead(-6, 100L)
        t.noteNoAudio(60_100L)
        assertTrue(t.summary()!!.contains("longestRunMs=60000"))
    }

    @Test
    fun `the parser reads the new line and the old one the same way`() {
        assertEquals(7L, ReadFaultFacts.of("readErrors=3 firstCode=-6(DEAD_OBJECT) longestRun=3 longestRunMs=7").longestRunMs)
        assertEquals(7L, ReadFaultFacts.of("readErrors=3 firstCode=-6(DEAD_OBJECT) longestRun=3 longestRunMs=7 emptyReads=2 recoveredMs=900").longestRunMs)
    }

    @Test
    fun `zero reads that were recovered still say so even under the empty-read threshold`() {
        val t = ReadFaultTally()
        t.onRead(0, 0L)
        t.noteNoAudio(1_500L)
        t.closeRunRecovered(1_500L)
        val line = t.summary()
        assertTrue(line, line != null && line.contains("recoveredMs=1500"))
    }

    // ---- the sum of lost time and the hang-up clip (BabApps #569 r4, design §7, T16) ----

    @Test
    fun `T16 lost runs are summed, and a recovered one is not lost`() {
        val t = ReadFaultTally(sumLost = true)
        t.onRead(-6, 0L); t.noteNoAudio(1_000L); t.onRead(4096, 1_020L) // lost 1000 ms
        t.onRead(-6, 5_000L); t.noteNoAudio(7_000L); t.onRead(4096, 7_020L) // lost 2000 ms
        t.onRead(-6, 9_000L); t.noteNoAudio(12_000L); t.closeRunRecovered(12_000L) // recovered 3000 ms

        val line = t.summary()!!

        assertEquals(3_000L, t.lostMs)
        assertTrue(line, line.endsWith(" recoveredMs=3000 lostMs=3000 unreturnedMs=0"))
        assertEquals("the longest single run is still the longest, not the sum", 2_000L, ReadFaultFacts.of(line).longestRunMs)
        assertEquals(3_000L, ReadFaultFacts.of(line).lostMs)
    }

    @Test
    fun `T16b a tally that does not sum (the VoIP paths) says nothing about lostMs`() {
        val t = ReadFaultTally()
        t.onRead(-6, 0L); t.noteNoAudio(1_000L); t.onRead(4096, 1_020L)
        assertFalse(t.summary()!!.contains("lostMs"))
        assertEquals(0L, ReadFaultFacts.of(t.summary()).lostMs)
        assertEquals(0L, ReadFaultFacts.of(null).lostMs)
    }

    @Test
    fun `T16c a run that outlives the call is cut at the hang-up for both the longest run and the sum`() {
        var endedAt: Long? = null
        val t = ReadFaultTally(sumLost = true, clipAt = { endedAt })
        t.onRead(-6, 10_000L)
        endedAt = 12_000L
        t.noteNoAudio(60_000L) // the phone sat dead for a minute after the hang-up

        assertEquals("the open run counts only to the hang-up", 2_000L, t.longestRunMs)
        t.onRead(4096, 61_000L)
        assertEquals(2_000L, t.lostMs)
        assertEquals(2_000L, t.longestRunMs)
    }

    @Test
    fun `T16d a run that began after the hang-up is not a loss at all`() {
        val t = ReadFaultTally(sumLost = true, clipAt = { 5_000L })
        t.onRead(-6, 20_000L); t.noteNoAudio(30_000L); t.onRead(4096, 30_020L)
        assertEquals(0L, t.lostMs)
        assertEquals(0L, t.longestRunMs)
    }

    @Test
    fun `T16e a run closed as recovered with an unfilled part counts that part as lost`() {
        val t = ReadFaultTally(sumLost = true)
        t.onRead(-6, 0L); t.noteNoAudio(10_000L)
        t.closeRunRecovered(10_000L, unfilledMs = 4_000L)
        assertEquals(6_000L, t.recoveredMs)
        assertEquals(4_000L, t.lostMs)
    }

    @Test
    fun `T16f a run awaiting its fill is recovered if filled and lost if not, once`() {
        val filled = ReadFaultTally(sumLost = true)
        filled.onRead(-6, 0L); filled.noteNoAudio(2_000L); filled.closeRunAwaitingFill(2_000L)
        filled.onRead(4096, 2_020L) // the good read must not close it as lost
        filled.settleFill(true)
        assertEquals(2_000L, filled.recoveredMs); assertEquals(0L, filled.lostMs)

        val unfilled = ReadFaultTally(sumLost = true)
        unfilled.onRead(-6, 0L); unfilled.noteNoAudio(2_000L); unfilled.closeRunAwaitingFill(2_000L)
        unfilled.onRead(4096, 2_020L)
        unfilled.settleFill(false)
        unfilled.settleFill(false) // a second call changes nothing
        assertEquals(0L, unfilled.recoveredMs); assertEquals(2_000L, unfilled.lostMs); assertEquals(2_000L, unfilled.longestRunMs)
    }
}
