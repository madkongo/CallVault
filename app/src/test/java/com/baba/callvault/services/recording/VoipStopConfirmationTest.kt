package com.baba.callvault.services.recording

import com.baba.callvault.server.CaptureDiagnosticsSlot
import com.baba.callvault.server.CaptureRecoveryLog
import com.baba.callvault.server.RecordingSession
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.verdict.FinishState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #693: an app call stopped because a carrier call was answered. The recorder's "recording" flag then reads true for the
 * carrier capture that started at once, not for the app call. The app call's stop is confirmed by its own finish line; the flag
 * decides only when there is no line for this capture.
 */
class VoipStopConfirmationTest {

    private class Capture(var line: String) : RecordingSession {
        override fun start() = Unit
        override fun stop() = Unit
        override fun captureDiagnostics(): String = line
        override fun finishLine(): String = line
    }

    private fun started(id: Long) = FinishLine.line(id, FinishLine.State.UNFINALISED, null, null)
    private fun finalised(id: Long) = FinishLine.line(id, FinishLine.State.FINALISED, true, true)

    @Test
    fun `the app call stopped for a carrier call is published when its own finish is FINALISED, though the recorder reads busy`() {
        // The app call (id 167) is recording; the carrier answers; its stop begins; the carrier capture (168) is accepted while the
        // app call is still finishing; then the app call's file is FINALISED.
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.startAccepted(167)
        val meet = Capture(started(167))
        slot.stopBegan(meet)
        slot.startAccepted(168)
        meet.line = finalised(167)
        val diagnostics = slot.value

        val verdict = RecorderFinish.stopVerdict(recorderReadsRecording = true, diagnostics = diagnostics, ownId = 167)

        assertEquals(RecorderFinish.StopVerdict.STOPPED_BY_FINISH, verdict)
        assertEquals("its finish is its own, not the carrier capture's", FinishState.FINALISED, RecorderFinish.atRelease(diagnostics, expectedId = 167).state)
    }

    @Test
    fun `the app call is published when it finished before the carrier capture was accepted`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.startAccepted(167)
        val meet = Capture(started(167))
        slot.stopBegan(meet)
        meet.line = finalised(167)
        slot.sessionEnded(meet)
        slot.value // the app's late poll, or any read, may already have frozen the finished line
        slot.startAccepted(168)
        val diagnostics = slot.value

        assertEquals(RecorderFinish.StopVerdict.STOPPED_BY_FINISH, RecorderFinish.stopVerdict(true, diagnostics, 167))
        assertEquals(FinishState.FINALISED, RecorderFinish.atRelease(diagnostics, expectedId = 167).state)
        assertEquals("the carrier capture's own line is still the current one", 168L, FinishLine.parse(diagnostics)!!.id)
    }

    @Test
    fun `an app call still finishing while the recorder has moved on is stopped, and its finish is waited for`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.startAccepted(167)
        val meet = Capture(started(167))
        slot.stopBegan(meet)
        slot.startAccepted(168)
        val diagnostics = slot.value

        assertEquals(RecorderFinish.StopVerdict.STOPPED_BY_FINISH, RecorderFinish.stopVerdict(true, diagnostics, 167))
        assertTrue("the late path waits for its own line", RecorderFinish.atRelease(diagnostics, expectedId = 167).waitLate)
    }

    @Test
    fun `a recorder still on this app call is not stopped, and goes to the orphan check and the rescue`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.startAccepted(167)
        val diagnostics = slot.value // no stop reached the recorder: its answer is still this capture's started line

        assertEquals(RecorderFinish.StopVerdict.STILL_RECORDING, RecorderFinish.stopVerdict(true, diagnostics, 167))
    }

    @Test
    fun `with no finish line for this capture, the recorder's flag decides`() {
        assertEquals(RecorderFinish.StopVerdict.STILL_RECORDING, RecorderFinish.stopVerdict(true, null, 167))
        assertEquals("an older recorder gave no id", RecorderFinish.StopVerdict.STILL_RECORDING, RecorderFinish.stopVerdict(true, finalised(167), null))
        assertEquals("another capture's line is never this one's", RecorderFinish.StopVerdict.STILL_RECORDING, RecorderFinish.stopVerdict(true, started(168), 167))
        assertEquals(RecorderFinish.StopVerdict.STOPPED, RecorderFinish.stopVerdict(false, null, 167))
        assertEquals(RecorderFinish.StopVerdict.STOPPED, RecorderFinish.stopVerdict(false, started(167), 167))
    }

    @Test
    fun `a final line of this capture confirms the stop even when it is the current line`() {
        assertEquals(RecorderFinish.StopVerdict.STOPPED_BY_FINISH, RecorderFinish.stopVerdict(true, finalised(167), 167))
        assertFalse(RecorderFinish.stopVerdict(true, finalised(167), 167) == RecorderFinish.StopVerdict.STILL_RECORDING)
    }
}
