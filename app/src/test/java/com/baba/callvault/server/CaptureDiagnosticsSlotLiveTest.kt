package com.baba.callvault.server

import com.baba.callvault.server.encoder.FinishLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #432 (§2c): once a stop has begun, the recorder answers with THAT session's diagnostics, read live, so an answer
 * given while the encoder is still finishing carries its finish line and never the previous call's levels; and the late
 * finish (levels, then the FINALISED line) reaches the app's late poll.
 */
class CaptureDiagnosticsSlotLiveTest {

    private class Finishing(var line: String, var levels: String = "") : RecordingSession {
        var reads = 0
        override fun start() = Unit
        override fun stop() = Unit
        override fun captureDiagnostics(): String { reads++; return listOf(levels, line).filter { it.isNotEmpty() }.joinToString("\n") }
    }

    @Test
    fun `a stop that has begun answers with its own session, not the previous call's levels`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.sessionEnded(Finishing(FinishLine.line(1, FinishLine.State.FINALISED, true, true), levels = "capture levels: previous call"))
        val next = Finishing(FinishLine.line(2, FinishLine.State.UNFINALISED, null, null))
        slot.stopBegan(next)
        assertFalse(slot.value.contains("previous call"))
        assertEquals(2L, FinishLine.parse(slot.value)!!.id)
    }

    @Test
    fun `a session still finishing is read live until its line flips, then frozen`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        val s = Finishing(FinishLine.line(3, FinishLine.State.UNFINALISED, null, null))
        slot.sessionEnded(s, "route=direct")
        assertEquals(FinishLine.State.UNFINALISED, FinishLine.parse(slot.value)!!.state)
        s.levels = "capture levels: late"
        s.line = FinishLine.line(3, FinishLine.State.FINALISED, true, true)
        val done = slot.value
        assertTrue(done.contains("capture levels: late"))
        assertTrue(done.startsWith("route=direct"))
        assertTrue(FinishLine.parse(done)!!.confirmed)
        val readsAfterFreeze = s.reads
        assertEquals(done, slot.value)
        assertEquals("the finished session is no longer held or read", readsAfterFreeze, s.reads)
    }

    @Test
    fun `a session that cannot be read still answers, without a finish line, which the app reads as unknown`() {
        val slot = CaptureDiagnosticsSlot(CaptureRecoveryLog())
        slot.stopBegan(object : RecordingSession {
            override fun start() = Unit
            override fun stop() = Unit
            override fun captureDiagnostics(): String = throw IllegalStateException("boom")
        })
        assertEquals(null, FinishLine.parse(slot.value))
    }
}
