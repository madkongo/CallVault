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

    private fun mix(l: CaptureLevels, mutedOrHeldAtMs: Long = -1L) =
        MixResult(appCallMix = false, farHeard = null, levels = l, uptimeAtStartMs = 1_000_000L, mutedOrHeldAtMs = mutedOrHeldAtMs)

    @Test
    fun `a lost capture that never came back is part silent and counts as a failed call`() {
        val m = mix(levels(120_000L, 60_000L))
        assertEquals(CaptureSilence.Verdict.PART_SILENT, m.silence)
        assertTrue(m.healthPartSilent)
        assertTrue(m.healthHeardAnything == true)
    }

    @Test
    fun `a mute sampled inside the zero tail keeps the call Verified`() {
        val m = mix(levels(120_000L, 60_000L), mutedOrHeldAtMs = 1_000_000L + 100_000L)
        assertEquals(CaptureSilence.Verdict.SOUND, m.silence)
        assertFalse(m.healthPartSilent)
    }

    @Test
    fun `a mute long before the tail does not excuse it`() {
        val m = mix(levels(120_000L, 60_000L), mutedOrHeldAtMs = 1_000_000L + 5_000L)
        assertEquals(CaptureSilence.Verdict.PART_SILENT, m.silence)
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
}
