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
import com.baba.callvault.server.encoder.EncoderPump
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReopenTailTest {
    private fun tail(immediate: Boolean = false, resume: Boolean = false, end: Boolean = false) {
        val h = LoopHarness(240000, { if (it < 200000) 3840 else -6 },
            MutableList(12) { index -> OpenPlan.Ok({ if (resume && index >= 2) 3840 else -6 }) },
            modeAt = { if (end && it >= 220000) 0 else 2 })
        h.exactStop = true
        // A blind final stretch exercises D3 through the exact stop, unless DOWN froze L.
        h.watchReady = { it < 236000 }
        if (immediate) h.betweenInstallAndStart = { if (h.startCalls == 4) h.stopRequested = true }
        h.capture()
        assertTrue(h.events.toString(), h.startCalls >= 3)
        val r = RunTimeline()
        val result = DirectEncodeLoop(h.queue, EncoderPump(r), 2, 1, LiveCaptureZeroRun.begin(),
            { true }, DebugFaults.NONE, nowMs = { h.clock.now }).run()
        r.levels = CaptureLevels.parse(result.levelsLine)!!
        val ms = ReadFaultFacts.verdictMs(h.readFaultLines.single())
        val expected = when {
            resume -> 0L
            end -> h.modeReads.last { it < 220000 } - 200000L
            else -> h.clock.now - 200000L
        }
        assertEquals(h.events.toString(), expected, ms)
        if (resume) return
        assertEquals(r.track.line(), expected / 100, r.windows.toLong())
        if (immediate) assertEquals(expected * 48, r.silence)
        if (!immediate && !end) {
            assertEquals(40000L, ms)
            assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT, "read faults"), r.outcome(ms))
        }
    }

    @Test fun backoff() = tail()
    @Test fun afterStart() = tail(immediate = true)
    @Test fun confirmedEnd() = tail(end = true)
    @Test fun positivePcm() = tail(resume = true)
}
