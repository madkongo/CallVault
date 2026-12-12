package com.baba.callvault.services.recording.handoff

import com.baba.callvault.services.recording.handoff.HandoffEarlyEnd.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffEarlyEndTest {

    private val max = 3

    @Test
    fun `a drain that threw ends the recording and the track must be stopped`() {
        val o = HandoffEarlyEnd.decide(drainThrew = true, rearms = 0, maxRearms = max, stopRequested = false)
        assertEquals(Outcome.BUDGET_SPENT, o)
        assertTrue(o.endsRecording)
    }

    @Test
    fun `a pending stop wins over a spent budget, because the call is simply over`() {
        val o = HandoffEarlyEnd.decide(false, rearms = max, maxRearms = max, stopRequested = true)
        assertEquals(Outcome.STOP_REQUESTED, o)
        assertFalse(o.endsRecording)
    }

    @Test
    fun `a pending stop wins over a drain that threw`() {
        assertEquals(Outcome.STOP_REQUESTED, HandoffEarlyEnd.decide(true, rearms = 0, maxRearms = max, stopRequested = true))
    }

    @Test
    fun `with budget left an early end is rebuilt, not ended`() {
        val o = HandoffEarlyEnd.decide(false, rearms = max - 1, maxRearms = max, stopRequested = false)
        assertEquals(Outcome.REBUILD, o)
        assertFalse(o.endsRecording)
    }

    @Test
    fun `a stop between drains is a normal end that the normal path tears down`() {
        val o = HandoffEarlyEnd.decide(false, rearms = 0, maxRearms = max, stopRequested = true)
        assertEquals(Outcome.STOP_REQUESTED, o)
        assertFalse(o.endsRecording)
    }

    @Test
    fun `a failed rebuild ends the recording`() {
        assertTrue(Outcome.REBUILD_FAILED.endsRecording)
    }

    @Test
    fun `the always-on line carries reason, rebuild outcome, elapsed seconds and the stop result`() {
        val line = HandoffEarlyEnd.timelineLine("invalidated", Outcome.REBUILD_FAILED, 1, max, 3_040L, stopAccepted = true)
        assertTrue(line, "exit=invalidated" in line)
        assertTrue(line, "outcome=rebuild failed" in line)
        assertTrue(line, "rebuilds=1/$max" in line)
        assertTrue(line, "elapsed=3.0s" in line)
        assertTrue(line, "heldTrackStop=accepted" in line)
        assertTrue("refused" in HandoffEarlyEnd.timelineLine("x", Outcome.BUDGET_SPENT, 3, max, 0, false))
        assertTrue("none held" in HandoffEarlyEnd.timelineLine("x", Outcome.BUDGET_SPENT, 3, max, 0, null))
    }
}

/**
 * Review C116: the rebuild budget counts trouble, not minutes of a long call, and the pipe's write end has one owner.
 */
class HandoffEarlyEndBudgetTest {

    @Test
    fun `a segment that ran healthily gives the rebuilds back`() {
        assertEquals(0, HandoffEarlyEnd.rearmsAfterSegment(rearms = 3, segmentElapsedMs = HandoffEarlyEnd.HEALTHY_SEGMENT_MS))
        assertEquals(0, HandoffEarlyEnd.rearmsAfterSegment(rearms = 2, segmentElapsedMs = 10 * 60_000L))
    }

    @Test
    fun `a segment that died quickly keeps counting`() {
        assertEquals(3, HandoffEarlyEnd.rearmsAfterSegment(rearms = 3, segmentElapsedMs = HandoffEarlyEnd.HEALTHY_SEGMENT_MS - 1))
        assertEquals(1, HandoffEarlyEnd.rearmsAfterSegment(rearms = 1, segmentElapsedMs = 0L))
    }

    @Test
    fun `the fourth abnormal exit of a long call is rebuilt when every earlier segment ran healthily`() {
        var rearms = 0
        repeat(5) {
            rearms = HandoffEarlyEnd.rearmsAfterSegment(rearms, segmentElapsedMs = 4 * 60_000L)
            assertEquals(Outcome.REBUILD, HandoffEarlyEnd.decide(false, rearms, 3, stopRequested = false))
            rearms++
        }
    }

    @Test
    fun `a track that dies the instant it is created still runs out of budget`() {
        var rearms = 0
        var ended = false
        repeat(10) {
            if (ended) return@repeat
            rearms = HandoffEarlyEnd.rearmsAfterSegment(rearms, segmentElapsedMs = 200L)
            if (HandoffEarlyEnd.decide(false, rearms, 3, false).endsRecording) ended = true else rearms++
        }
        assertTrue(ended)
        assertEquals(3, rearms)
    }

    // ---- review of the port (M4): the pause is for a burst only ----

    @Test
    fun `the first rebuild after a healthy segment is immediate`() {
        // C116 has given the rebuilds back (rearms 0) and the segment ran well over 30 s.
        assertEquals(0L, HandoffEarlyEnd.backoffBeforeRebuildMs(rearmsSoFar = 0, segmentMs = HandoffEarlyEnd.HEALTHY_SEGMENT_MS))
    }

    @Test
    fun `a rebuild inside a burst waits the back-off`() {
        assertEquals(HandoffEarlyEnd.REARM_BACKOFF_MS, HandoffEarlyEnd.backoffBeforeRebuildMs(rearmsSoFar = 1, segmentMs = 200L))
        // Rebuilds still counted although this segment was longer than the burst: it was not healthy yet.
        assertEquals(HandoffEarlyEnd.REARM_BACKOFF_MS, HandoffEarlyEnd.backoffBeforeRebuildMs(rearmsSoFar = 2, segmentMs = 5_000L))
    }

    @Test
    fun `a first capture that died quickly waits the back-off before its first rebuild`() {
        assertEquals(HandoffEarlyEnd.REARM_BACKOFF_MS, HandoffEarlyEnd.backoffBeforeRebuildMs(rearmsSoFar = 0, segmentMs = 900L))
    }

    // ---- BabApps item 104: one budget rule, C116's give-back plus a pause and five tries ----

    @Test
    fun `five rebuilds with a 400 ms pause before each`() {
        assertEquals(5, HandoffEarlyEnd.MAX_REARMS)
        assertEquals(400L, HandoffEarlyEnd.REARM_BACKOFF_MS)
    }

    @Test
    fun `the four invalidations in one second of the OnePlus log are all rebuilt`() {
        // Segments of 0.9 s, 0.09 s, 0.45 s and 0.52 s, as in the 12 Nov log: the old budget of three ended the recording.
        var rearms = 0
        for (ms in listOf(900L, 90L, 450L, 520L)) {
            rearms = HandoffEarlyEnd.rearmsAfterSegment(rearms, ms)
            assertEquals(Outcome.REBUILD, HandoffEarlyEnd.decide(false, rearms, HandoffEarlyEnd.MAX_REARMS, stopRequested = false))
            rearms++
        }
        assertEquals(Outcome.REBUILD, HandoffEarlyEnd.decide(false, rearms, HandoffEarlyEnd.MAX_REARMS, stopRequested = false))
    }

    @Test
    fun `a burst of quick invalidations still gives up once the five are spent`() {
        var rearms = 0
        repeat(HandoffEarlyEnd.MAX_REARMS) {
            rearms = HandoffEarlyEnd.rearmsAfterSegment(rearms, 50L)
            assertEquals(Outcome.REBUILD, HandoffEarlyEnd.decide(false, rearms, HandoffEarlyEnd.MAX_REARMS, false))
            rearms++
        }
        rearms = HandoffEarlyEnd.rearmsAfterSegment(rearms, 50L)
        assertEquals(Outcome.BUDGET_SPENT, HandoffEarlyEnd.decide(false, rearms, HandoffEarlyEnd.MAX_REARMS, false))
    }

    @Test
    fun `the pipe write end is closed once by its owner when native left it open`() {
        val closed = mutableListOf<Int>()
        val owner = HandoffPipeOwner(writeFd = 42) { closed += it }
        owner.close()
        owner.close()
        assertEquals(listOf(42), closed)
    }

    @Test
    fun `the pipe write end is never closed by the owner after native closed it on a clean stop`() {
        val closed = mutableListOf<Int>()
        val owner = HandoffPipeOwner(writeFd = 42) { closed += it }
        owner.nativeClosedIt()
        owner.close()
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `a failing close is reported once and does not throw`() {
        val owner = HandoffPipeOwner(writeFd = 7) { throw IllegalStateException("EBADF") }
        owner.close()
        owner.close()
    }

    // ---- N2-148: a reader that is gone cannot be rebuilt ----

    @Test
    fun `PIPE_BROKEN means the encoder is gone, so it ends the recording at once with no rebuild`() {
        val o = HandoffEarlyEnd.decide(false, rearms = 0, maxRearms = 3, stopRequested = false,
            exit = AudioHandoffNative.DrainExit.PIPE_BROKEN, encoderAlive = true)
        assertEquals(Outcome.REBUILD_FAILED, o)
        assertTrue(o.endsRecording)
    }

    @Test
    fun `a stage that hit its cap ends the recording at once with no rebuild`() {
        assertEquals(Outcome.REBUILD_FAILED, HandoffEarlyEnd.decide(false, 0, 3, false,
            exit = AudioHandoffNative.DrainExit.STAGE_FULL, encoderAlive = true))
    }

    @Test
    fun `an invalidated track with a dead encoder is not rebuilt`() {
        assertEquals(Outcome.REBUILD_FAILED, HandoffEarlyEnd.decide(false, 0, 3, false,
            exit = AudioHandoffNative.DrainExit.INVALIDATED, encoderAlive = false))
    }

    @Test
    fun `an invalidated track with a live encoder is still rebuilt, and a stop still wins`() {
        assertEquals(Outcome.REBUILD, HandoffEarlyEnd.decide(false, 0, 3, false,
            exit = AudioHandoffNative.DrainExit.INVALIDATED, encoderAlive = true))
        assertEquals(Outcome.STOP_REQUESTED, HandoffEarlyEnd.decide(false, 0, 3, true,
            exit = AudioHandoffNative.DrainExit.PIPE_BROKEN, encoderAlive = false))
    }
}
