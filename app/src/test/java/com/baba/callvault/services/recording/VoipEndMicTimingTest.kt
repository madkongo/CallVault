package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.verdict.AppCallEvidence
import com.baba.callvault.services.recording.verdict.FinishState
import com.baba.callvault.system.health.MicPrivacy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #432 round 6 (R5-1 / B5-1): on a deferred app-call finish the end-of-call Microphone read and its stamp are taken at the
 * STOP, not after the up-to-7 s finish gate, so the 3 s "taken soon after the end" rule measures against the real end.
 */
class VoipEndMicTimingTest {
    private val src = listOf(File("src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt"), File("app/src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt")).first { it.isFile }.readText()

    private fun ev() = AppCallEvidence(levels = null, finish = FinishState.FINALISED, endedAtElapsedMs = 0L)

    @Test
    fun `with the finish pending 6 s, a read that returned 1 s after the stop is used`() {
        assertEquals(1, ev().withMicReading(MicPrivacy.State.BLOCKED, 60_000L, 1_000L).micReads)
    }

    @Test
    fun `a read that returned 4 s after the stop is dropped`() {
        assertEquals(0, ev().withMicReading(MicPrivacy.State.BLOCKED, 60_000L, 4_000L).micReads)
    }

    @Test
    fun `a toggle read after a 7 s wait, measured against the stop, is not used`() {
        assertEquals(0, ev().withMicReading(MicPrivacy.State.BLOCKED, 60_000L, 7_300L).micReads)
    }

    @Test
    fun `the deferred path stamps the end and starts the read at the stop, before the finish gate`() {
        val end = src.substringAfter("private fun endRecording(").substringBefore("private fun finishCallEnd(")
        val stamp = end.indexOf("endedAtElapsed = android.os.SystemClock.elapsedRealtime()")
        val read = end.indexOf("EndMicRead.start(")
        val gate = end.indexOf("VoipFinishGate.await(")
        assertTrue("stamped at the stop", stamp in 0 until gate)
        assertTrue("read started at the stop", read in 0 until gate)
        assertTrue(src.contains("c.endedAtElapsed ?:"))
    }

    @Test
    fun `an unread start id never switches the finish gate off`() {
        assertTrue(!src.contains("voipStartIdUnread"))
        val r = RecorderFinish.atRelease(com.baba.callvault.server.encoder.FinishLine.line(9, com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED, null, null),
            expectedId = null, memo = RecorderFinish.IdMemo(), binder = Any())
        assertTrue("still waited for", r.waitLate)
    }

    @Test
    fun `the decode loop ends strictly before the watchdog`() {
        assertTrue(ScrcpyLevelDecode.BOUND_MS + 5_000L < ScrcpyLevelDecode.WATCHDOG_MS)
    }
}
