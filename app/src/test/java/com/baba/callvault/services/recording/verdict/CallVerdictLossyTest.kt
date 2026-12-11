package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.data.health.UnverifiedReason
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #432 §2e, brief correction 6: a level record decoded from a lossy file (the scrcpy fallback's Opus or AAC) supports only
 * "heard" or "no sound". The exact-zero rules (a side lost, Microphone access off, a silent tail) never run on it, and a cut decode
 * is "not measured", never silence.
 */
class CallVerdictLossyTest {

    private fun track(seconds: Int, p0: Int, p1: Int, tailZeroSeconds: Int = 0): CaptureLevelTrack {
        val b = CaptureLevelTrack.Builder(2)
        repeat(seconds * 10) { b.add(intArrayOf(p0, p1)) }
        repeat(tailZeroSeconds * 10) { b.add(intArrayOf(0, 0)) }
        return b.build()
    }

    private fun facts(t: CaptureLevelTrack, lossy: Boolean = true, blockedAt: List<Long> = emptyList()) = CallFacts(
        path = CapturePath.SCRCPY_DAEMON, finish = FinishState.FINALISED, sizeBytes = 100_000L, track = t,
        connection = Connection.Yes(0L), trackLossy = lossy, micBlockedAtMs = blockedAt,
    )

    @Test
    fun `a decoded track that was heard is not Verified, it is not measured`() {
        assertEquals(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), CallVerdict.judge(facts(track(60, 5000, 5000))))
    }

    @Test
    fun `a decoded track with no sound at all is still named as no sound`() {
        assertEquals(CallOutcome.Failed(FailureReason.NO_SOUND), CallVerdict.judge(facts(track(60, 50, 0))))
    }

    @Test
    fun `one zero channel in a decoded track is never a lost side`() {
        val out = CallVerdict.judge(facts(track(60, 0, 5000)))
        assertEquals(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), out)
    }

    @Test
    fun `a zero tail in a decoded track is never part silent, and a blocked mic reading names nothing`() {
        assertEquals(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), CallVerdict.judge(facts(track(30, 5000, 5000, tailZeroSeconds = 60))))
        assertEquals(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), CallVerdict.judge(facts(track(30, 5000, 5000, tailZeroSeconds = 60), blockedAt = listOf(20_000L))))
    }

    @Test
    fun `a cut decode that heard nothing in its part is not silence`() {
        assertEquals(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), CallVerdict.judge(facts(track(60, 0, 0).markedTruncated())))
    }

    @Test
    fun `the same exact track measured live still gets the exact-zero rules`() {
        val out = CallVerdict.judge(facts(track(60, 0, 5000), lossy = false))
        assertEquals(true, out is CallOutcome.Failed)
    }
}
