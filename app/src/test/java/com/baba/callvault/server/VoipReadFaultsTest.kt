package com.baba.callvault.server

import com.baba.callvault.server.encoder.FinishLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #432 §2d: the app-call capture reports how long each side was lost to failed reads, so rule 8 can judge it. */
class VoipReadFaultsTest {

    @Test
    fun `a side that stopped reading is lost from that moment to the end of the capture`() {
        assertEquals("voip read faults: nearMs=40000 farMs=0", VoipReadFaults.line(nearFailedAtMs = 20_000L, farFailedAtMs = -1L, endMs = 60_000L))
        assertNull(VoipReadFaults.line(-1L, -1L, 60_000L))
    }

    @Test
    fun `the longest side is read back, and an older recorder's text reads as none`() {
        val text = listOf("sync ...", "voip read faults: nearMs=1200 farMs=35000", FinishLine.line(1, FinishLine.State.FINALISED, true, true)).joinToString("\n")
        assertEquals(35_000L, VoipReadFaults.longestMsIn(text))
        assertEquals(0L, VoipReadFaults.longestMsIn("sync ..."))
        assertEquals(0L, VoipReadFaults.longestMsIn(null))
        assertEquals("the generic tally key is not confused with it", 0L, ReadFaultFacts.of("voip read faults: nearMs=1200 farMs=35000").longestRunMs)
    }

    @Test
    fun `an app call whose far side stopped reading 40 s before the end is part silent with read faults`() {
        val track = com.baba.callvault.services.recording.verdict.CaptureLevelTrack.Builder(2).also { b -> repeat(600) { b.add(intArrayOf(5000, 5000)) } }.build()
        val levels = CaptureLevels(2, 60_000L, 5000, 5000, track = track)
        val e = com.baba.callvault.services.recording.verdict.AppCallEvidence(
            levels = levels, connection = com.baba.callvault.services.recording.verdict.Connection.Yes(0L),
            finish = com.baba.callvault.services.recording.verdict.FinishState.FINALISED, readFaultMs = 40_000L,
        )
        val out = com.baba.callvault.services.recording.verdict.CallVerdict.judge(
            com.baba.callvault.services.recording.verdict.AppCallVerdict.facts(100_000L, false, true, e),
        )
        assertEquals(true, out is com.baba.callvault.data.health.CallOutcome.Failed)
    }
}
