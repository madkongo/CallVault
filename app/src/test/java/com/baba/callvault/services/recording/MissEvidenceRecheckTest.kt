package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.MissEvidenceRecheck.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #561: the #29 gate ("is anything capturing for a call?") ran the moment the start failed, before WhatsApp opened its own
 * capture (vcRec=1 about 10 s after detection in the reporter's log), so every failed app call stayed silent. The evidence is now
 * read again, off the start thread, for a bounded window while the same call is live, and the decision is said.
 */
class MissEvidenceRecheckTest {
    /** A fake scheduler: each scheduled step is kept with its delay and run by the test, in order. */
    private class Steps {
        val delays = ArrayList<Long>()
        private val queue = ArrayDeque<() -> Unit>()
        val schedule: (Long, () -> Unit) -> Unit = { ms, block -> delays += ms; queue.addLast(block) }
        fun runAll() { while (queue.isNotEmpty()) queue.removeFirst()() }
    }

    private fun run(readings: List<Boolean?>, sameCall: () -> Boolean = { true }, delays: LongArray = longArrayOf(3_000, 6_000, 9_000)): Triple<List<Decision>, Steps, Int> {
        val steps = Steps()
        val decided = ArrayList<Decision>()
        var reads = 0
        var waited = 0
        MissEvidenceRecheck(delays, steps.schedule).run(
            evidence = { readings[reads++] },
            sameCall = sameCall,
            waiting = { waited++ },
            decided = { decided += it },
        )
        steps.runAll()
        assertEquals("one decision, always", 1, decided.size)
        return Triple(decided, steps, waited)
    }

    @Test
    fun `a call capture open at once - told at once, nothing scheduled`() {
        val (d, steps, waited) = run(listOf(true))
        assertEquals(listOf(Decision.TOLD_AT_ONCE), d)
        assertTrue(steps.delays.isEmpty())
        assertEquals(0, waited)
    }

    @Test
    fun `the calling app opens its capture a few seconds later (the #561 log) - told on the later check`() {
        val (d, steps, waited) = run(listOf(false, false, true))
        assertEquals(listOf(Decision.TOLD_LATER), d)
        assertEquals(listOf(3_000L, 3_000L), steps.delays)
        assertEquals(1, waited)
    }

    @Test
    fun `no call capture in the whole window - quiet (issue #29 still holds)`() {
        val (d, steps, _) = run(listOf(false, false, false, false))
        assertEquals(listOf(Decision.QUIET_NO_CAPTURE), d)
        assertEquals("bounded: one check per delay, never more", listOf(3_000L, 3_000L, 3_000L), steps.delays)
    }

    @Test
    fun `the call ends before any capture was seen - quiet, no more reads`() {
        var live = true
        val steps = Steps()
        val decided = ArrayList<Decision>()
        var reads = 0
        MissEvidenceRecheck(longArrayOf(3_000, 6_000, 9_000), steps.schedule).run({ reads++; false }, { live }, {}, { decided += it })
        live = false
        steps.runAll()
        assertEquals(listOf(Decision.QUIET_CALL_ENDED), decided)
        assertEquals(1, reads)
    }

    @Test
    fun `the last reading is unreadable - told, never kept quiet on an unknown`() {
        val (d, _, _) = run(listOf(false, false, false, null))
        assertEquals(listOf(Decision.TOLD_UNREADABLE), d)
    }

    @Test
    fun `an unreadable reading mid-window is not a verdict - the next check decides`() {
        val (d, _, _) = run(listOf(null, null, true))
        assertEquals(listOf(Decision.TOLD_LATER), d)
    }

    @Test
    fun `the production window reaches past the 10 s the reporter's WhatsApp took, and stays bounded`() {
        assertTrue(MissEvidenceRecheck.DELAYS_MS.last() >= 20_000L)
        assertTrue(MissEvidenceRecheck.DELAYS_MS.last() <= 30_000L)
        assertTrue(MissEvidenceRecheck.DELAYS_MS.size <= 10)
    }

    @Test
    fun `the coordinator's #29 gate goes through the recheck, and a thrown start is labelled by its own reason`() {
        val src = File(com.baba.callvault.guards.GuardKit.mainRoot, "services/recording/VoipRecordingCoordinator.kt").readText()
        val gate = src.substringAfter("private fun reportMissedIfReal(").substringBefore("\n    }\n")
        assertTrue(gate, gate.contains("MissEvidenceRecheck"))
        assertTrue(src.contains("VoipOutcome.failedStartReason("))
    }
}
