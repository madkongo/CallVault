/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** G02-D3 (#393, R1-M2): one BOOTTIME clock, the conversion, the offset line and the drift. */
class CompositeClockTest {

    @Test fun `the conversion keeps the tightest of three paired reads`() {
        // gaps: 8 ms, 1 ms, 5 ms. The middle one brackets the BOOTTIME read best; offset = boot - mid(before, after).
        val reads = ArrayDeque(listOf(Triple(1_000L, 9_000_000L, 8_001_000L), Triple(100_000_000L, 1_000_000_100L, 101_000_000L), Triple(200_000_000L, 1_000_000_200L, 205_000_000L)))
        val c = ClockConverter({ reads.removeFirst() })
        val r = c.rebase()
        assertEquals(1_000_000L, r.gapNanos)
        assertEquals(1_000_000_100L - 100_500_000L, r.offsetNanos)
        assertEquals(500L + r.offsetNanos, c.monotonicToBoottime(500L))
    }

    @Test fun `a step of 6 ms is a CLOCK_STEP and re-bases, 4 ms is not`() {
        var offset = 1_000_000_000L
        val c = ClockConverter({ val m = 5_000_000_000L; Triple(m, m + offset, m) })
        assertFalse("the first measure is not a step", c.rebase().step)
        offset += 4_000_000L
        assertFalse(c.rebase().step)
        offset += 6_000_000L
        val r = c.rebase()
        assertTrue(r.step)
        assertEquals(offset, c.offsetNanos)
    }

    @Test fun `the offset line is due at a segment start and every 60 seconds`() {
        val line = OffsetLineClock(60_000)
        line.segmentStart(0)
        assertFalse(line.due(59_999)); assertTrue(line.due(60_000)); assertFalse(line.due(61_000)); assertTrue(line.due(120_000))
        line.segmentStart(130_000)
        assertFalse("the segment start itself wrote the line", line.due(130_001))
        assertTrue(line.due(190_000))
    }

    @Test fun `a stream clock that runs 0 point 1 percent fast stays inside one 20 ms slot for 60 minutes when its timestamp is refreshed`() {
        val rate = 48_000
        val clock = StreamClock(rate)
        val chunk = 960 // 20 ms
        val realRate = rate * 1.001 // frames per real second
        var worst = 0.0
        var frame = 0L
        val chunks = 60 * 60 * 50
        for (i in 0 until chunks) {
            val actualNanos = (frame / realRate * 1e9).toLong()
            if (i % 25 == 0) clock.refresh(actualNanos to frame) // getTimestamp, about once a second
            val placed = clock.place(frame, actualNanos + 160_000_000L, chunk)
            worst = maxOf(worst, abs(placed.nanos - actualNanos) / 1e6)
            frame += chunk
        }
        assertTrue("worst placement error $worst ms must stay under one 20 ms slot", worst < 20.0)
        assertEquals("the drift is reported in ppm", 1000.0, clock.driftPpm, 15.0)
    }

    @Test fun `without any timestamp a chunk is placed by its read moment and flagged untrusted, with no drift correction`() {
        val clock = StreamClock(48_000)
        val p = clock.place(0, 1_000_000_000L, 960)
        assertTrue(p.untrusted)
        assertEquals(1_000_000_000L - 20_000_000L, p.nanos)
        clock.refresh(null)
        assertTrue("a failed refresh keeps it untrusted", clock.place(960, 1_020_000_000L, 960).untrusted)
        assertEquals(0.0, clock.driftPpm, 0.0)
    }

    @Test fun `a failed refresh after a good one keeps the last good reference`() {
        val clock = StreamClock(48_000)
        clock.refresh(2_000_000_000L to 48_000L)
        clock.refresh(null)
        val p = clock.place(48_000 + 960, 2_050_000_000L, 960) // a real read moment (r5 M4 checks the stamp against it); it used to pass 0
        assertFalse(p.untrusted)
        assertEquals(2_000_000_000L + 20_000_000L, p.nanos)
    }

    // ---- r5 M4: a wrong stamp is not trusted ----

    @Test fun `a stamp that places a chunk a minute ahead of its read moment is replaced by the read moment and flagged`() {
        val c = StreamClock(16_000)
        c.refresh(10_000_000_000L to 0L)
        val readNs = 10_300_000_000L
        val good = c.place(firstFrame = 4_000, readNanos = readNs, chunkFrames = 640)
        assertFalse("a placement near the read is trusted", good.untrusted)
        // the frame position was reset by the HAL: the stamp now says the chunk is 60 s later than it was read
        c.refresh(70_000_000_000L to 0L)
        val bad = c.place(firstFrame = 4_000, readNanos = readNs, chunkFrames = 640)
        assertTrue(bad.untrusted)
        assertEquals("placed by its read moment", readNs - 640 * 1_000_000_000L / 16_000, bad.nanos)
    }
}
