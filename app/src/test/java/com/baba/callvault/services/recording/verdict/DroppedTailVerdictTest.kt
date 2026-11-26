package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.data.health.UnverifiedReason
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #432 round 2, B1-3: a tail the native drain had to drop is lost audio: never Verified, never "recorded". */
class DroppedTailVerdictTest {

    private fun facts(droppedMs: Long): CallFacts {
        val b = CaptureLevelTrack.Builder(2)
        repeat(600) { b.add(intArrayOf(5000, 5000)) }
        return CallFacts(
            path = CapturePath.HANDOFF, finish = FinishState.FINALISED, sizeBytes = 100_000L, track = b.build(),
            connection = Connection.Yes(0L), droppedTailMs = droppedMs,
        )
    }

    @Test
    fun `more than 2 s dropped is part silent, tail dropped`() {
        assertEquals(CallOutcome.Failed(FailureReason.PART_SILENT, "tail dropped"), CallVerdict.judge(facts(3_000L)))
    }

    @Test
    fun `up to 2 s dropped is not verified`() {
        assertEquals(CallOutcome.Unverified(UnverifiedReason.FINISH_UNFINALISED), CallVerdict.judge(facts(500L)))
        assertEquals(CallOutcome.Unverified(UnverifiedReason.FINISH_UNFINALISED), CallVerdict.judge(facts(2_000L)))
    }

    @Test
    fun `nothing dropped is unchanged`() {
        assertEquals(CallOutcome.Verified, CallVerdict.judge(facts(0L)))
    }
}
