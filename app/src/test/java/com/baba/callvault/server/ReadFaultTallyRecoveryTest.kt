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
        assertTrue(line, line.endsWith(" recoveredMs=10000"))
        assertEquals(2_400L, ReadFaultTally.longestRunMsIn(line))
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
        assertEquals(0L, ReadFaultTally.longestRunMsIn(line))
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
        assertEquals(7L, ReadFaultTally.longestRunMsIn("readErrors=3 firstCode=-6(DEAD_OBJECT) longestRun=3 longestRunMs=7"))
        assertEquals(7L, ReadFaultTally.longestRunMsIn("readErrors=3 firstCode=-6(DEAD_OBJECT) longestRun=3 longestRunMs=7 emptyReads=2 recoveredMs=900"))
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
}
