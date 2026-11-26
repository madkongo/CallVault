package com.baba.callvault.services.recording

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #432 round 3, item 5: playable without a duration key, when the first sample can be read. */
class PlayableDecisionTest {
    @Test
    fun `a container that reports no duration but gives a first sample is playable`() {
        assertTrue(PlayableFile.decide(trackCount = 1, durationUs = null, firstSampleBytes = 120))
    }

    @Test
    fun `no track, or neither a duration nor a sample, is not playable`() {
        assertFalse(PlayableFile.decide(trackCount = 0, durationUs = 5_000_000L, firstSampleBytes = 120))
        assertFalse(PlayableFile.decide(trackCount = 1, durationUs = null, firstSampleBytes = -1))
        assertFalse(PlayableFile.decide(trackCount = 1, durationUs = 0L, firstSampleBytes = 0))
        assertTrue(PlayableFile.decide(trackCount = 1, durationUs = 5_000_000L, firstSampleBytes = -1))
    }
}
