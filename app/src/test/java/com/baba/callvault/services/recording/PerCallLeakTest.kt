package com.baba.callvault.services.recording

import com.baba.callvault.server.CaptureDiagnosticsSlot
import com.baba.callvault.server.CaptureRecoveryLog
import com.baba.callvault.server.RecordingSession
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.verdict.FinishState
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #432 round 3, N1: the previous capture's line never answers for the new one. */
class PerCallLeakTest {

    private class Finishing(var line: String) : RecordingSession {
        override fun start() = Unit
        override fun stop() = Unit
        override fun captureDiagnostics() = line
        override fun finishLine() = line
    }

    @Test
    fun `a start accepted while the previous capture still finishes says its own id, and the old FINALISED line is never the new call's`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        val a = Finishing(FinishLine.line(4, FinishLine.State.UNFINALISED, null, null))
        slot.sessionEnded(a, "route=direct")
        slot.startAccepted(5L)
        assertEquals(5L, RecorderFinish.startedId(slot.value))
        a.line = FinishLine.line(4, FinishLine.State.FINALISED, true, true)
        val memo = RecorderFinish.IdMemo()
        assertEquals(FinishState.UNFINALISED, RecorderFinish.atRelease(slot.value, expectedId = 5L).state)
        // With no id known, the newest line is the current capture's (5, still started), never 4's FINALISED.
        assertEquals(5L, RecorderFinish.atRelease(slot.value, expectedId = null, memo = memo, binder = Any()).id)
        // The late poll for capture 4 still finds its own line.
        assertEquals(FinishState.FINALISED, RecorderFinish.afterLate(slot.value, 4L) { false })
    }

    @Test
    fun `a capture whose start failed on both paths has a final FAILED line, with no wait`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.startAccepted(7L)
        slot.captureFailed(7L)
        val r = RecorderFinish.atRelease(slot.value, expectedId = 7L)
        assertEquals(FinishState.UNFINALISED, r.state)
        assertEquals(true, r.finalNow)
    }

    @Test
    fun `the previous capture's line is answered before the recovery summary, so its late poll can read it`() {
        val recovery = CaptureRecoveryLog()
        val slot = CaptureDiagnosticsSlot(recovery)
        val a = Finishing(FinishLine.line(4, FinishLine.State.UNFINALISED, null, null))
        slot.sessionEnded(a)
        slot.startAccepted(5L)
        a.line = FinishLine.line(4, FinishLine.State.FINALISED, true, true)
        recovery.note("VoIP far-party sink", "rebuilt")
        slot.sessionEnded(Finishing(FinishLine.line(5, FinishLine.State.FINALISED, true, true)))
        assertEquals(FinishState.FINALISED, RecorderFinish.afterLate(slot.value, 4L) { false })
    }
}
