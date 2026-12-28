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
import com.baba.callvault.server.ReadFaultFacts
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

    @Test
    fun `a fault line only in the process-global recovery summary is not this call's fault`() {
        val line = CaptureFaultLines.threadFailed("direct encode", "boom")
        val own = "a=1\n$line"
        val others = "a=1" + com.baba.callvault.server.CaptureRecoveryLog.MARKER + line
        assertTrue(CaptureFaultLines.threadDiedIn(own))
        assertFalse(CaptureFaultLines.threadDiedIn(others))
    }

    @Test
    fun `the wording is pinned, the writer and the VoIP parser agree with the matcher`() {
        assertEquals("direct encode failed and the capture ended there: boom", CaptureFaultLines.threadFailed("direct encode", "boom"))
        assertEquals(" failed and the capture ended there:", CaptureFaultLines.THREAD_FAILED_MARK)
        val voip = CaptureFaultLines.threadFailed("VoIP capture loop", "boom")
        assertTrue(com.baba.callvault.services.recording.RecorderHealthText.fault(voip) != null)
    }

    @Test
    fun `the evidence line carries the flag even when another rule wins`() {
        val f = facts(threadDied = true).copy(daemonLost = true)
        val text = CallVerdict.evidence(f, CallVerdict.judge(f)).render()
        assertTrue(text, text.contains("thread_died=true"))
        val clean = facts()
        assertTrue(CallVerdict.evidence(clean, CallVerdict.judge(clean)).render().contains("thread_died=false"))
    }

    @Test
    fun `the app-call evidence builder reads the fault from the capture health`() {
        val line = CaptureFaultLines.threadFailed("VoIP capture loop", "boom")
        fun ev(health: String?) = com.baba.callvault.services.recording.VoipRecordingCoordinator.appCallEvidence(
            io.mockk.mockk(relaxed = true), null, health, 1_000L, false, io.mockk.mockk(relaxed = true), 0L, FinishState.FINALISED,
        )
        assertTrue(ev("x=1\n$line").captureThreadDied)
        assertFalse(ev("x=1").captureThreadDied)
        assertFalse(ev(null).captureThreadDied)
    }

    /** [sound] windows of sound and [gap] windows of lost audio filled with silence, 100 ms each (BabApps #569, #571). */
    private fun factsWithGap(sound: Int, gap: Int, readFaultMs: Long): CallFacts {
        val b = CaptureLevelTrack.Builder(2)
        repeat(sound / 2) { b.add(intArrayOf(5000, 5000)) }
        repeat(gap) { b.addGap() }
        repeat(sound - sound / 2) { b.add(intArrayOf(5000, 5000)) }
        return CallFacts(
            path = CapturePath.DIRECT, finish = FinishState.FINALISED, sizeBytes = 100_000L, track = b.build(),
            connection = Connection.Yes(0L), readFaultMs = readFaultMs,
        )
    }

    @Test
    fun `a 2_4 s gap the capture recovered from is an incomplete file, never a failed capture`() {
        // The recorder reopened the record and filled the time: the read-fault time of a recovered run is 0, the gap is in the track.
        assertEquals(CallOutcome.Unverified(UnverifiedReason.GAP_RESUMED), CallVerdict.judge(factsWithGap(sound = 76, gap = 24, readFaultMs = 0L)))
    }

    @Test
    fun `an unrecovered 2_4 s tail on a 10 s call is still a lost capture`() {
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT, "read faults"), CallVerdict.judge(factsWithGap(sound = 100, gap = 0, readFaultMs = 2_400L)))
    }

    @Test
    fun `a recovered run beside a long call does not read as a lost capture`() {
        assertEquals(CallOutcome.Unverified(UnverifiedReason.GAP_RESUMED), CallVerdict.judge(factsWithGap(sound = 1_000, gap = 100, readFaultMs = 0L)))
    }

    @Test fun appEvidenceExcludesHistory() {
        val history = com.baba.callvault.server.CaptureRecoveryLog.MARKER + "voip read faults: nearMs=45000 farMs=0"
        val evidence = com.baba.callvault.services.recording.VoipRecordingCoordinator.appCallEvidence(
            io.mockk.mockk(relaxed = true), null, "clean" + history, 1000L, false, io.mockk.mockk(relaxed = true), 0L, FinishState.FINALISED,
        )
        assertEquals(0L, evidence.readFaultMs)
    }

    @Test
    fun returnedAudioLeavesAGapOnly() {
        val prefix = "readErrors=9 longestRun=3 longestRunMs=45000 recoveredMs=0 lostMs=45000 unreturnedMs="
        val returned = factsWithGap(750, 450, ReadFaultFacts.verdictMs(prefix + "0"))
        assertEquals(0L, returned.readFaultMs)
        val outcome = CallVerdict.judge(returned)
        assertEquals(CallOutcome.Unverified(UnverifiedReason.GAP_RESUMED), outcome)
        assertEquals(45, GapStatement.of(outcome, returned.track, false)?.seconds)
        val lost = returned.copy(readFaultMs = ReadFaultFacts.verdictMs(prefix + "31000"))
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT, "read faults"), CallVerdict.judge(lost))
    }
}
