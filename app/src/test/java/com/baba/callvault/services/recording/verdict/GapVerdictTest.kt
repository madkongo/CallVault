package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D2 round 2, H3: a recording with a takeover gap is never "Verified". The file is missing real seconds of the call, so the verdict says
 * so (an unverified call with the reason GAP_RESUMED) and the user's later steps (notice, details file) read the same fact.
 */
class GapVerdictTest {
    private val loud = 3_000

    private fun track(build: CaptureLevelTrack.Builder.() -> Unit) = CaptureLevelTrack.Builder(2).apply(build).build()

    private fun facts(t: CaptureLevelTrack) = CallFacts(
        path = CapturePath.HANDOFF, finish = FinishState.FINALISED, sizeBytes = 500_000L, track = t, connection = Connection.Yes(0L),
        noSoundReason = FailureReason.NO_SOUND, nearChannel = 0, nearSource = "app",
    )

    private fun CaptureLevelTrack.Builder.sound(n: Int) = repeat(n) { add(intArrayOf(loud, loud)) }

    @Test
    fun `sound, a gap, sound again is not verified - it is unverified for the gap`() {
        val outcome = CallVerdict.judge(facts(track { sound(50); repeat(300) { addGap() }; sound(50) }))
        assertTrue(outcome.toString(), outcome is CallOutcome.Unverified)
        assertEquals(com.baba.callvault.data.health.UnverifiedReason.GAP_RESUMED, (outcome as CallOutcome.Unverified).reason)
    }

    @Test
    fun `the same call without a gap is still verified`() {
        assertEquals(CallOutcome.Verified, CallVerdict.judge(facts(track { sound(100) })))
    }

    @Test
    fun `a failure still wins over the gap - a side lost for the whole call is named, not softened`() {
        val outcome = CallVerdict.judge(facts(track { repeat(60) { add(intArrayOf(loud, 0)) }; repeat(100) { addGap() }; repeat(60) { add(intArrayOf(loud, 0)) } }))
        assertTrue(outcome.toString(), outcome is CallOutcome.Failed)
    }
}
