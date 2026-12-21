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

        assertEquals(RecorderFinish.StopVerdict.STILL_RECORDING_OWN_LINE_CURRENT, RecorderFinish.stopVerdict(true, diagnostics, 167))
        assertTrue(RecorderFinish.stopVerdict(true, diagnostics, 167).stillRecording)
    }

    @Test
    fun `with no finish line for this capture, the recorder's flag decides, and says why`() {
        assertEquals(RecorderFinish.StopVerdict.STILL_RECORDING_NO_OWN_LINE, RecorderFinish.stopVerdict(true, null, 167))
        assertEquals("an older recorder gave no id", RecorderFinish.StopVerdict.STILL_RECORDING_NO_ID, RecorderFinish.stopVerdict(true, finalised(167), null))
        assertEquals("another capture's line is never this one's", RecorderFinish.StopVerdict.STILL_RECORDING_NO_OWN_LINE, RecorderFinish.stopVerdict(true, started(168), 167))
        assertEquals(RecorderFinish.StopVerdict.STOPPED, RecorderFinish.stopVerdict(false, null, 167))
        assertEquals(RecorderFinish.StopVerdict.STOPPED, RecorderFinish.stopVerdict(false, started(167), 167))
    }

    @Test
    fun `a malformed or old-format finish line is no line, and the busy recorder keeps it not stopped`() {
        for (text in listOf("finish: id=167 state=DONE mux=ok eos=ok", "finish: id=167 state=FINALISED", "finish: 167 FINALISED",
            "finish: id=abc state=FINALISED mux=ok eos=ok", "route=direct\ncapture levels: ch=2")) {
            val v = RecorderFinish.stopVerdict(true, text, 167)
            assertEquals(text, RecorderFinish.StopVerdict.STILL_RECORDING_NO_OWN_LINE, v)
            assertTrue(v.stillRecording)
        }
    }

    @Test
    fun `a final line of this capture confirms the stop even when it is the current line`() {
        assertEquals(RecorderFinish.StopVerdict.STOPPED_BY_FINISH, RecorderFinish.stopVerdict(true, finalised(167), 167))
    }

    @Test
    fun `the recorder's speaker turns are read only after a plain stop, never once another capture was accepted`() {
        assertTrue(RecorderFinish.StopVerdict.STOPPED.speakerTurnsAreOwn)
        assertFalse(RecorderFinish.StopVerdict.STOPPED_BY_FINISH.speakerTurnsAreOwn)
        RecorderFinish.StopVerdict.values().filter { it.stillRecording }.forEach { assertFalse(it.speakerTurnsAreOwn) }
    }

    @Test
    fun `every verdict prints a closed log key`() {
        RecorderFinish.StopVerdict.values().forEach { assertTrue(it.logKey, Regex("[a-z0-9][a-z0-9_.:-]{0,39}").matches(it.logKey)) }
    }

    @Test
    fun `a finished capture still answered live keeps its final line when the next start is accepted, without an earlier read`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.startAccepted(167)
        val meet = Capture(started(167))
        slot.stopBegan(meet)
        meet.line = finalised(167) // no slot.value read in between: the slot still holds it live
        slot.startAccepted(168)
        val diagnostics = slot.value

        assertEquals(FinishState.FINALISED, RecorderFinish.atRelease(diagnostics, expectedId = 167).state)
        assertEquals(168L, FinishLine.parse(diagnostics)!!.id)
    }

    @Test
    fun `the app call's teardown ending after the carrier start never hides the carrier capture's started line`() {
        // The posted teardown (sessionEnded, on the recorder's worker) runs after the carrier start was accepted on a binder thread.
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.startAccepted(167)
        val meet = Capture(started(167))
        slot.stopBegan(meet)
        slot.startAccepted(168)
        slot.sessionEnded(meet)
        assertEquals("the carrier capture learns its own id", 168L, RecorderFinish.startedId(slot.value))
        meet.line = finalised(167)
        val diagnostics = slot.value
        assertEquals(168L, FinishLine.parse(diagnostics)!!.id)
        assertEquals(RecorderFinish.StopVerdict.STOPPED_BY_FINISH, RecorderFinish.stopVerdict(true, diagnostics, 167))
        assertEquals(FinishState.FINALISED, RecorderFinish.atRelease(diagnostics, expectedId = 167).state)
    }

    @Test
    fun `a stop that begins only after the next start was accepted never hides the next capture's started line`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.startAccepted(167)
        val meet = Capture(started(167))
        slot.startAccepted(168)
        slot.stopBegan(meet)
        assertEquals(168L, RecorderFinish.startedId(slot.value))
    }

    @Test
    fun `the coordinator asks with this call's own finish id and reads speaker turns only after a plain stop`() {
        // A source check: the coordinator's end path needs a Context and a live recorder binder, so it is not run on the JVM.
        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }
        val source = java.io.File(root, "com/baba/callvault/services/recording/VoipRecordingCoordinator.kt").readText()
        assertTrue(source.contains("RecorderFinish.stopVerdict(recorderReadsRecording, diagnostics, voipStartFinishId)"))
        assertTrue(source.contains("hostIsStart && stopVerdict.speakerTurnsAreOwn"))
        assertTrue("the id is read before it is cleared",
            source.indexOf("RecorderFinish.stopVerdict(") < source.indexOf("voipStartFinishId = null"))
    }
}
