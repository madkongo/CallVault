package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A full run of zero chunks on an unmuted mic is a re-take only when Android says the record is silenced (or will not say). */
class QuietMicStreakQuietRunTest {

    private fun QuietMicStreak.feed(count: Int, answer: () -> Boolean?): Int =
        (0 until count).count { onChunk(allZero = true, paused = false, silencedOnRun = answer) }

    @Test
    fun `a full run that Android says is not silenced is no re-take and is counted once`() {
        val streak = QuietMicStreak(limit = 15)
        assertEquals(0, streak.feed(15 * 4) { false })
        assertEquals(1, streak.quietRunsAvoided)
        assertEquals(4, streak.quietRunRechecks)
    }

    @Test
    fun `a run that Android says is silenced is re-taken`() {
        assertEquals(1, QuietMicStreak(limit = 15).feed(15) { true })
    }

    @Test
    fun `a run Android will not answer is re-taken as before`() {
        assertEquals(1, QuietMicStreak(limit = 15).feed(15) { null })
    }

    @Test
    fun `a silencing that begins in the middle of a long quiet run is re-taken at the next check`() {
        val streak = QuietMicStreak(limit = 15)
        var silenced = false
        assertEquals(0, streak.feed(15 * 10) { silenced })
        silenced = true
        assertEquals(1, streak.feed(15) { silenced })
    }

    @Test
    fun `speech between two quiet runs makes them two counted runs`() {
        val streak = QuietMicStreak(limit = 15)
        streak.feed(15) { false }
        streak.onChunk(allZero = false, paused = false)
        streak.feed(15) { false }
        assertEquals(2, streak.quietRunsAvoided)
    }

    @Test
    fun `the answer is not asked before the run is full`() {
        var asked = 0
        QuietMicStreak(limit = 15).feed(14) { asked++; false }
        assertEquals(0, asked)
    }

    @Test
    fun `the diagnostics line says how many re-takes were avoided and is empty when none were`() {
        val streak = QuietMicStreak(limit = 15)
        assertEquals("", streak.diagnostics())
        streak.feed(30) { false }
        val line = streak.diagnostics()
        assertTrue(line, line.contains("Android says not silenced: no re-take"))
        assertEquals(listOf(line), QuietMicStreak.linesIn("x\n$line\ny"))
    }

    @Test
    fun `the diagnostics carry the longest unflagged run and its re-checks`() {
        val streak = QuietMicStreak(limit = 15)
        streak.feed(15 * 4) { false }              // 60 chunks = 1200 ms, 4 checks
        streak.onChunk(allZero = false, paused = false)
        streak.feed(15) { false }                  // a shorter one
        val line = streak.diagnostics()
        assertTrue(line, line.contains("longest 1200ms"))
        assertTrue(line, line.contains("4 checks"))
    }

    @Test
    fun `a single unflagged run past 10 s adds its own line once and it reaches the always-on filter`() {
        val streak = QuietMicStreak(limit = 15)
        streak.feed(15 * 33) { false }             // 495 chunks = 9.9 s
        assertEquals(0, streak.longRuns)
        assertTrue(!streak.diagnostics().contains("over 10 s"))
        streak.feed(15 * 10) { false }             // well past 10 s
        assertEquals(1, streak.longRuns)
        val lines = QuietMicStreak.linesIn(streak.diagnostics())
        assertEquals(1, lines.count { it.contains("over 10 s") })
        streak.onChunk(allZero = false, paused = false)
        streak.feed(15 * 40) { false }
        assertEquals(2, streak.longRuns)
    }

    @Test
    fun `a run Android flags silenced does not count as a long unflagged run`() {
        val streak = QuietMicStreak(limit = 15)
        streak.feed(15 * 40) { true }
        assertEquals(0, streak.longRuns)
    }
}
