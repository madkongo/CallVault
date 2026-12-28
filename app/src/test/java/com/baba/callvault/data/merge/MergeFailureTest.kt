package com.baba.callvault.data.merge

import com.baba.callvault.ui.common.messageRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MergeFailureTest {
    @Test fun distinctReasons() {
        assertEquals(com.baba.callvault.R.string.merge_tracks, MergeFailure.MULTIPLE_TRACKS.messageRes())
        assertEquals(com.baba.callvault.R.string.merge_partition, MergeFailure.INCOMPLETE.messageRes())
        assertEquals(com.baba.callvault.R.string.merge_details, MergeFailure.DETAILS.messageRes())
    }

    private val opus = MergeFormat.Shape("audio/opus", 48_000, 1)

    @Test
    fun `every failure has words for the screen`() {
        MergeFailure.values().forEach { assertNotEquals(it.name, 0, it.messageRes()) }
    }

    @Test
    fun `incompatible recordings name the first difference, channels before format before rate`() {
        assertEquals(MergeFailure.CHANNELS_MISMATCH, MergeFormat.incompatibilityFailure(opus, opus.copy(channels = 2)))
        assertEquals(MergeFailure.FORMAT_MISMATCH, MergeFormat.incompatibilityFailure(opus, opus.copy(mime = "audio/mp4a-latm")))
        assertEquals(MergeFailure.SAMPLE_RATE_MISMATCH, MergeFormat.incompatibilityFailure(opus, opus.copy(sampleRate = 16_000)))
        assertEquals(null, MergeFormat.incompatibilityFailure(opus, opus.copy()))
    }

    @Test
    fun `the log sentence is English and never empty`() {
        MergeFailure.values().forEach { assertTrue(it.name, it.log.length > 10) }
    }

    @Test
    fun `an outcome built from a failure carries its log sentence as the reason`() {
        assertEquals(MergeFailure.NEEDS_TWO.log, MergeService.Outcome.Refused(MergeFailure.NEEDS_TWO).reason)
        assertEquals(MergeFailure.FOLDER_MISSING, MergeService.Outcome.Failed(MergeFailure.FOLDER_MISSING).failure)
    }
}
