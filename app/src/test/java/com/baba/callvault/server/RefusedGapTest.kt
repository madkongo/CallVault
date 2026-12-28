/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.encoder.EncoderIo
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.OutputEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RefusedGapTest {
    private class Busy(val timeline: RunTimeline, var remaining: Int) : EncoderIo by timeline {
        private var format = true
        private var eos = false
        override fun dequeueInput(timeoutUs: Long): Int {
            if (timeline.frames < 288000 || remaining == 0) return 0
            remaining--
            return -1
        }
        override fun queueEos(index: Int) { eos = true }
        override fun dequeueOutput(timeoutUs: Long): OutputEvent = when {
            format -> { format = false; OutputEvent.FormatChanged }
            eos -> OutputEvent.Buffer(0, 0, false, true)
            else -> OutputEvent.TryAgain
        }
    }

    private fun returnedStall(dropLast: Boolean) {
        val h = LoopHarness(7600, { when (it) {
            6000L -> -6
            in 6020L until 7580L -> 0
            else -> 3840
        } })
        h.first.emptyReadMs = 0
        h.capture()
        assertEquals(0L, ReadFaultFacts.verdictMs(h.readFaultLines.single()))
        val r = RunTimeline()
        val io = Busy(r, if (dropLast) 16 else 4)
        val pump = EncoderPump(io)
        val result = DirectEncodeLoop(h.queue, pump, 2, 1, LiveCaptureZeroRun.begin(), { true }, DebugFaults.NONE).run()
        assertTrue(pump.finish().confirmed)
        r.levels = CaptureLevels.parse(result.levelsLine)!!
        assertEquals(h.recoveryText(), 15, r.windows)
        assertEquals(72000L + (if (dropLast) 960L else 0L), result.gaps.splicedFrames)
        assertEquals(if (dropLast) 2L else 1L, result.gaps.zeroPiecesDropped)
        assertTrue(result.gaps.spans.isEmpty())
        assertEquals(if (dropLast) 288000L else 288960L, r.frames)
        assertEquals(0L, r.silence)
        assertEquals(15, r.track.gapWindows(60, 75))
        assertEquals(com.baba.callvault.data.health.CallOutcome.Unverified(
            com.baba.callvault.data.health.UnverifiedReason.GAP_RESUMED), r.outcome())
    }

    @Test fun speechAfterRefusal() = returnedStall(false)
    @Test fun finalRefusal() = returnedStall(true)
}
