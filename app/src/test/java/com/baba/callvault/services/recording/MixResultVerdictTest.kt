package com.baba.callvault.services.recording

import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.CaptureSilence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #416/#409/#410 through the real [MixResult] the recording service builds at call end: the same object that decides
 * the Home card's outcome and the notification, not only the helpers under it.
 */
class MixResultVerdictTest {

    private fun levels(millis: Long, tailZero: Long, recovered: Long = 0L) =
        CaptureLevels(channels = 2, millis = millis, peak0 = 3_000, peak1 = 3_000, trailingZeroMs = tailZero, recoveredZeroMs = recovered)

    private val start = 1_000_000L

    private fun mix(l: CaptureLevels, guard: CallGuardSampler.Seen = CallGuardSampler.Seen()) =
        MixResult(appCallMix = false, farHeard = null, levels = l, uptimeAtStartMs = start, guard = guard)

    /** A 120 s call whose last 60 s are exact zeros, so the tail starts 60 s in. */
    private val lostTail = levels(120_000L, 60_000L)

    @Test
    fun `a lost capture whose tail was positively checked as not held is part silent and counts as failed`() {
        val m = mix(lostTail, CallGuardSampler.Seen(holdKnownNotHeldAtMs = start + 100_000L))
        assertEquals(CaptureSilence.Verdict.PART_SILENT, m.silence)
        assertTrue(m.healthPartSilent)
        assertFalse(m.partSilentNotJudged)
    }

    @Test
    fun `a mute or hold sampled inside the zero tail keeps the call Verified`() {
        val m = mix(lostTail, CallGuardSampler.Seen(mutedOrHeldAtMs = start + 100_000L, holdKnownNotHeldAtMs = start + 90_000L))
        assertEquals(CaptureSilence.Verdict.SOUND, m.silence)
        assertFalse(m.healthPartSilent)
    }

    @Test
    fun `a mute long before the tail does not excuse it`() {
        val m = mix(lostTail, CallGuardSampler.Seen(mutedOrHeldAtMs = start + 5_000L, holdKnownNotHeldAtMs = start + 100_000L))
        assertEquals(CaptureSilence.Verdict.PART_SILENT, m.silence)
    }

    @Test
    fun `an unreadable hold sample inside the tail means no verdict, and says so`() {
        val m = mix(lostTail, CallGuardSampler.Seen(holdUnknownAtMs = start + 100_000L, holdKnownNotHeldAtMs = start + 90_000L))
        assertEquals(CaptureSilence.Verdict.SOUND, m.silence)
        assertTrue(m.partSilentNotJudged)
    }

    @Test
    fun `a tail with no successful hold read at all is not judged either`() {
        val m = mix(lostTail)
        assertEquals(CaptureSilence.Verdict.SOUND, m.silence)
        assertTrue(m.partSilentNotJudged)
    }

    @Test
    fun `a recorder that cannot report the zero run never gets a part silent verdict`() {
        val m = mix(lostTail, CallGuardSampler.Seen(holdKnownNotHeldAtMs = start + 100_000L, zeroRunUnsupported = true))
        assertEquals(CaptureSilence.Verdict.SOUND, m.silence)
        assertTrue(m.partSilentNotJudged)
    }

    @Test
    fun `a gap that recovered is no verdict at all`() {
        assertEquals(CaptureSilence.Verdict.SOUND, mix(levels(300_000L, 0L, recovered = 90_000L)).silence)
    }

    @Test
    fun `a silent call names the privacy toggle before another app and before Bluetooth`() {
        val silent = CaptureLevels(2, 60_000L, 0, 0)
        val all = MixResult(false, null, silent, route = CallAudioRoute.BLUETOOTH, micBlocked = true, otherRecorders = listOf("a"))
        assertEquals(NoSoundCause.MIC_OFF, all.noSoundCause)
        assertEquals(NoSoundCause.OTHER_APP, all.copy(micBlocked = false).noSoundCause)
        assertEquals(NoSoundCause.BLUETOOTH, all.copy(micBlocked = false, otherRecorders = null).noSoundCause)
        assertEquals(CaptureSilence.Verdict.NOTHING_HEARD, all.silence)
    }

    @Test
    fun `a died capture thread reaches the facts, also when set after the release`() {
        val m = mix(lostTail)
        assertFalse(m.facts(100_000L).captureThreadDied)
        assertTrue(m.copy(captureThreadDied = true).facts(100_000L).captureThreadDied)
        assertTrue(m.resolvedAfterRelease(finish = com.baba.callvault.services.recording.verdict.FinishState.FINALISED, connection = null, captureThreadDied = true).facts(100_000L).captureThreadDied)
        assertTrue(m.copy(captureThreadDied = true).resolvedAfterRelease(finish = com.baba.callvault.services.recording.verdict.FinishState.FINALISED, connection = null).facts(100_000L).captureThreadDied)
    }
}
