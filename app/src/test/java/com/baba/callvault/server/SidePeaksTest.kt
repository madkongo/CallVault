package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SidePeaksTest {
    private val bytes = 40

    private fun pcm(vararg v: Int): ByteArray {
        val out = ByteArray(bytes)
        v.forEachIndexed { i, s ->
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = (s shr 8).toByte()
        }
        return out
    }

    private val quiet = pcm()

    @Test
    fun farVoiceInOneChunkOfManyShowsInWindowPeak() {
        val p = SidePeaks(48_000)
        for (c in 0 until 500) {
            val far = if (c == 3) pcm(0, 900, -1200) else quiet
            p.accept(quiet, far, far, c * 960L)
        }
        val w = p.takeWindow()
        assertEquals(1200, w.far)
    }

    @Test
    fun silentLastChunkDoesNotZeroTheWindow() {
        val p = SidePeaks(48_000)
        p.accept(quiet, pcm(5000), pcm(5000), 0)
        p.accept(quiet, quiet, quiet, 960)
        assertEquals(5000, p.takeWindow().far)
    }

    @Test
    fun takeWindowResetsPeaksButHeardStays() {
        val p = SidePeaks(48_000)
        p.accept(pcm(300), pcm(5000), pcm(5000), 0)
        p.takeWindow()
        val w = p.takeWindow()
        assertEquals(0, w.far)
        assertEquals(0, w.near)
        assertTrue(p.heard)
    }

    @Test
    fun firstSecondIgnoresChunksAfterTheFirstSecond() {
        val p = SidePeaks(48_000)
        p.accept(pcm(200), pcm(300), pcm(300), 47_999)
        p.accept(pcm(9000), pcm(9000), pcm(9000), 48_000)
        assertEquals(200, p.firstSecondNear)
        assertEquals(300, p.firstSecondFar)
    }

    @Test
    fun minShortCountsAs32768() {
        val p = SidePeaks(48_000)
        p.accept(pcm(-32768), pcm(-32768), pcm(-32768), 0)
        val w = p.takeWindow()
        assertEquals(32768, w.near)
        assertEquals(32768, w.far)
    }

    @Test
    fun farAtOrBelowSilenceThresholdIsNotHeard() {
        val p = SidePeaks(48_000)
        p.accept(quiet, pcm(100, -100), pcm(100, -100), 0)
        assertFalse(p.heard)
        p.accept(quiet, pcm(101), pcm(101), 960)
        assertTrue(p.heard)
    }

    @Test
    fun heardUsesRawFarWhileWindowUsesAlignedFar() {
        val p = SidePeaks(48_000)
        p.accept(quiet, pcm(5000), quiet, 0)
        assertTrue(p.heard)
        assertEquals(0, p.takeWindow().far)
    }

    @Test
    fun farActiveIsPercentOfChunksAboveSilence() {
        val p = SidePeaks(48_000)
        for (c in 0 until 10) {
            val far = if (c < 4) pcm(2000) else pcm(50)
            p.accept(quiet, far, far, c * 960L)
        }
        assertEquals(40, p.takeWindow().farActivePercent)
        assertEquals(0, p.takeWindow().farActivePercent)
    }

    @Test
    fun nearSpeechIsCountedInMillisecondsOfChunksOverTheSpeechPeak() {
        val p = SidePeaks(48_000)
        repeat(2_400) { p.accept(pcm(SidePeaks.NEAR_SPEECH_PEAK + 1), quiet, quiet, it * 20L) }   // 1 s of speech
        repeat(2_400) { p.accept(pcm(SidePeaks.NEAR_SPEECH_PEAK - 1), quiet, quiet, it * 20L) }   // 1 s under the peak
        repeat(2_400) { p.accept(quiet, quiet, quiet, it * 20L) }
        assertEquals(1_000L, p.nearSpeechMs)
    }

    @Test
    fun farSpeechIsNeverNearSpeech() {
        val p = SidePeaks(48_000)
        repeat(100) { p.accept(quiet, pcm(20_000), pcm(20_000), it * 20L) }
        assertEquals(0L, p.nearSpeechMs)
    }

    @Test
    fun theNearSpeechPeakIsLowEnoughForQuietSpeakers() {
        assertEquals(600, SidePeaks.NEAR_SPEECH_PEAK)
    }
}
