package com.baba.callvault.services.recording

import com.baba.callvault.server.CaptureDiagnosticsSlot
import com.baba.callvault.server.CaptureRecoveryLog
import com.baba.callvault.server.RecordingSession
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.verdict.FinishState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** BabApps #432 round 2, B1-2: a finish line from an earlier capture is never read as this call's. */
class FinishIdTest {

    private val confirmed4 = FinishLine.line(4, FinishLine.State.FINALISED, true, true)

    @Test
    fun `an accepted start clears the previous call's answer and says its own id`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.sessionEnded(object : RecordingSession {
            override fun start() = Unit
            override fun stop() = Unit
            override fun captureDiagnostics() = "capture levels: old\n$confirmed4"
        })
        slot.startAccepted(5L)
        assertFalse(slot.value.contains("capture levels: old"))
        assertEquals(5L, RecorderFinish.startedId(slot.value))
        assertEquals(FinishState.UNFINALISED, RecorderFinish.atRelease(slot.value, expectedId = 5L).state)
    }

    @Test
    fun `a line that is not our own id is unknown`() {
        assertEquals(FinishState.UNKNOWN, RecorderFinish.atRelease(confirmed4, expectedId = 5L).state)
        assertEquals(FinishState.FINALISED, RecorderFinish.atRelease(confirmed4, expectedId = 4L).state)
    }

    @Test
    fun `with no id known from the start, a line not newer than the last one read is unknown, and a new recorder resets it`() {
        val memo = RecorderFinish.IdMemo()
        val binderA = Any()
        assertEquals(FinishState.FINALISED, RecorderFinish.atRelease(confirmed4, expectedId = null, memo = memo, binder = binderA).state)
        assertEquals(FinishState.UNKNOWN, RecorderFinish.atRelease(confirmed4, expectedId = null, memo = memo, binder = binderA).state)
        assertEquals("a restarted recorder counts from 1 again", FinishState.FINALISED,
            RecorderFinish.atRelease(FinishLine.line(1, FinishLine.State.FINALISED, true, true), expectedId = null, memo = memo, binder = Any()).state)
    }
}
