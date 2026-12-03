package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.UnverifiedReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * G02-D2 round 3, H3: the ONE end-of-call statement covers every gap of the call (the first, a later one in the stream, and a call that ended before the
 * check passed), and is made only for a call whose verdict is Unverified(GAP_RESUMED).
 */
class GapStatementTest {
    private val loud = 3_000
    private val gapped = CallOutcome.Unverified(UnverifiedReason.GAP_RESUMED)
    private fun track(build: CaptureLevelTrack.Builder.() -> Unit) = CaptureLevelTrack.Builder(2).apply(build).build()
    private fun CaptureLevelTrack.Builder.sound(n: Int) = repeat(n) { add(intArrayOf(loud, loud)) }

    @Test
    fun `the first gap and a later one in the stream are one statement with the TOTAL`() {
        val t = track { sound(50); repeat(20) { addGap() }; sound(100); repeat(30) { addGap() }; sound(50) } // 2 s then 3 s of gap
        assertEquals(GapStatement.Say(5, unchecked = false), GapStatement.of(gapped, t, unchecked = false))
    }

    @Test
    fun `a call that ended before the check passed says the rest could not be checked`() {
        val t = track { sound(20); repeat(15) { addGap() }; sound(40) }
        assertEquals(GapStatement.Say(2, unchecked = true), GapStatement.of(gapped, t, unchecked = true))
    }

    @Test
    fun `a gap is never said as 0 s and a part second rounds up`() {
        assertEquals(1, GapStatement.of(gapped, track { sound(10); addGap(); sound(10) }, false)!!.seconds)
        assertEquals(2, GapStatement.of(gapped, track { sound(10); repeat(11) { addGap() }; sound(10) }, false)!!.seconds)
        assertEquals(1, GapStatement.secondsOf(0)); assertEquals(1, GapStatement.secondsOf(-5)); assertEquals(1, GapStatement.secondsOf(1_000)); assertEquals(2, GapStatement.secondsOf(1_001))
    }

    @Test
    fun `nothing is said for any other verdict, or without a level record`() {
        val t = track { sound(10); repeat(20) { addGap() }; sound(10) }
        assertNull(GapStatement.of(CallOutcome.Verified, t, false))
        assertNull(GapStatement.of(CallOutcome.NotConnected, t, false))
        assertNull(GapStatement.of(CallOutcome.Failed(com.baba.callvault.data.health.FailureReason.ONE_SIDED), t, false))
        assertNull(GapStatement.of(gapped, null, false))
        assertNull("a call with no gap windows has nothing to say", GapStatement.of(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), track { sound(30) }, false))
    }

    @Test
    fun `r4 LOW - a gapped file whose verdict is unfinished, unmeasured or otherwise unchecked still gets the gap wording`() {
        val t = track { sound(10); repeat(20) { addGap() }; sound(10) }
        for (reason in listOf(UnverifiedReason.FINISH_UNFINALISED, UnverifiedReason.FINISH_UNKNOWN, UnverifiedReason.NOT_MEASURED, UnverifiedReason.CONNECTION_UNKNOWN, UnverifiedReason.TRUNCATED)) {
            assertEquals("$reason", GapStatement.Say(2, unchecked = false), GapStatement.of(CallOutcome.Unverified(reason), t, false))
        }
    }
}
