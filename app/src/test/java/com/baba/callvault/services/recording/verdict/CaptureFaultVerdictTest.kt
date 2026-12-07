/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.data.health.UnverifiedReason
import com.baba.callvault.server.CaptureFaultLines
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.ReadFaultTally
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #185 (C38): a capture whose read or encode thread died can no longer end Verified; counted read faults on a loop that kept running are unchanged. */
class CaptureFaultVerdictTest {

    private fun facts(threadDied: Boolean = false, readFaultMs: Long = 0L, finish: FinishState = FinishState.FINALISED): CallFacts {
        val b = CaptureLevelTrack.Builder(2)
        repeat(600) { b.add(intArrayOf(5000, 5000)) }
        return CallFacts(
            path = CapturePath.DIRECT, finish = finish, sizeBytes = 100_000L, track = b.build(),
            connection = Connection.Yes(0L), captureThreadDied = threadDied, readFaultMs = readFaultMs,
        )
    }

    @Test
    fun `a thread-died fault with a full level track is Unverified CAPTURE_FAULT`() {
        assertEquals(CallOutcome.Unverified(UnverifiedReason.CAPTURE_FAULT), CallVerdict.judge(facts(threadDied = true)))
    }

    @Test
    fun `only counted read faults leave the call Verified`() {
        assertEquals(CallOutcome.Verified, CallVerdict.judge(facts(readFaultMs = 1_000L)))
        assertEquals(CallOutcome.Verified, CallVerdict.judge(facts()))
    }

    @Test
    fun `a real failure still wins over the capture fault`() {
        assertEquals(CallOutcome.Failed(FailureReason.DAEMON_DIED), CallVerdict.judge(facts(threadDied = true).copy(daemonLost = true)))
        assertEquals(CallOutcome.NotConnected, CallVerdict.judge(facts(threadDied = true).copy(connection = Connection.No)))
    }

    @Test
    fun `the app-call path carries the fault into the verdict`() {
        val b = CaptureLevelTrack.Builder(2)
        repeat(600) { b.add(intArrayOf(5000, 5000)) }
        val t = b.build()
        val levels = CaptureLevels(2, t.millis, 5000, 5000, track = t)
        val f = AppCallVerdict.facts(400_000L, false, true, AppCallEvidence(levels, connection = Connection.Yes(0L), finish = FinishState.FINALISED, captureThreadDied = true))
        assertEquals(CallOutcome.Unverified(UnverifiedReason.CAPTURE_FAULT), CallVerdict.judge(f))
    }

    @Test
    fun `the fault line is found in the recorder text, whatever else is beside it`() {
        val direct = CaptureFaultLines.threadFailed("direct capture read", "boom")
        val voip = CaptureFaultLines.threadFailed("VoIP capture loop", null)
        assertTrue(CaptureFaultLines.threadDiedIn("a=1\n$direct\nfinish: id=3"))
        assertTrue(CaptureFaultLines.threadDiedIn(voip))
        assertTrue(CaptureFaultLines.threadDiedIn("direct encode failed and the capture ended there: x"))
    }

    @Test
    fun `read-fault summaries, side-ended lines, nothing and null are not a died thread`() {
        val tally = ReadFaultTally().apply { onRead(-6, 0L); onRead(-6, 40_000L) }
        assertFalse(CaptureFaultLines.threadDiedIn(tally.summary()))
        assertFalse(CaptureFaultLines.threadDiedIn(CaptureFaultLines.voipSideEnded("far", -6, 1_000L)))
        assertFalse(CaptureFaultLines.threadDiedIn(""))
        assertFalse(CaptureFaultLines.threadDiedIn(null))
    }
}
