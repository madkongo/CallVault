/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import com.baba.callvault.services.recording.echostart.FrameSwapRules.Codec
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Container
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Refusal
import com.baba.callvault.services.recording.echostart.FrameSwapRules.SecondLevels
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Shape
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Stretch
import com.baba.callvault.system.storage.repair.Mp4BoxWalk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #698, design D10 and D16: what the frame swap decides, without a codec. */
class FrameSwapRulesTest {

    private val opus = Shape("audio/opus", 48_000, 1)
    private val container = Container(opus, durationUs = 8_000_000, delaySamples = 312, paddingSamples = 100)

    @Test fun `an AAC frame takes the original's own time, irregular or negative, inside the swap and after it`() {
        val times = FrameSwapRules.writtenTimes(Codec.AAC, longArrayOf(-21_333, 41_333, 61_333), firstGranule = null)!!
        // The second argument is what the frame's own source says: the opening's grid in the swap, the original after it.
        assertEquals(listOf(-21_333L, 41_333L, 61_333L), listOf(times(0, 0), times(1, 21_333), times(2, 42_666)))
        assertEquals(81_333L, times(3, 81_333))
    }

    @Test fun `an Opus frame's time comes from its index and never from the time read back`() {
        val times = FrameSwapRules.writtenTimes(Codec.OPUS, longArrayOf(0, 13_500), firstGranule = 960)!!
        assertEquals(listOf(20_000L, 40_000L, 60_000L), listOf(times(0, 0), times(1, 13_500), times(2, 33_500)))
    }

    @Test fun `the Opus first time turns back into the same granule when the writer cuts its fraction off`() {
        for (granule in 0L..960L) {
            assertEquals(granule, FrameSwapRules.opusFirstTimeUs(granule)!! * 48_000 / 1_000_000)
        }
    }

    @Test fun `the first audio granule comes from the third page`() {
        val file = OggPages.file(granules = listOf(0x0102030405L, 7L))
        assertEquals(0x0102030405L, FrameSwapRules.firstAudioGranule(Mp4BoxWalk.of(file)))
    }

    @Test fun `the opening gives the first frames and the original goes on from the same frame`() {
        assertEquals(
            listOf(Stretch(fromOpening = true, skip = 0, count = 400), Stretch(fromOpening = false, skip = 400, count = Int.MAX_VALUE)),
            FrameSwapRules.stretches(swapFrames = 400),
        )
    }

    @Test fun `an opening of another codec, rate or channel count is refused`() {
        for (other in listOf(opus.copy(mime = "audio/mp4a-latm"), opus.copy(sampleRate = 44_100), opus.copy(channels = 2))) {
            assertEquals(Refusal.FORMAT, FrameSwapRules.refusal(opus, other, 700, 400))
        }
    }

    @Test fun `an opening with fewer frames than the swap is refused`() {
        assertEquals(Refusal.FRAME_COUNT, FrameSwapRules.refusal(opus, opus, openingFrames = 399, swapFrames = 400))
        assertEquals("nor is a swap of nothing one", Refusal.FRAME_COUNT, FrameSwapRules.refusal(opus, opus, openingFrames = 399, swapFrames = 0))
    }

    @Test fun `swapping every frame needs an opening of exactly as many`() {
        assertEquals(Refusal.FRAME_COUNT, FrameSwapRules.writtenRefusal(written = 700, openingFrames = 701, swapFrames = 700))
    }

    @Test fun `a container that says anything else is refused`() {
        assertEquals(Refusal.DURATION, FrameSwapRules.containerRefusal(container, container.copy(durationUs = 8_000_001)))
        assertEquals(Refusal.ENCODER_DELAY, FrameSwapRules.containerRefusal(container, container.copy(delaySamples = 0)))
        assertEquals(Refusal.ENCODER_DELAY, FrameSwapRules.containerRefusal(container, container.copy(paddingSamples = 0)))
    }

    @Test fun `a frame one microsecond off is refused, inside the swap too`() {
        assertEquals(Refusal.FRAME_TIME, FrameSwapRules.frameRefusal(3, swapFrames = 400, originalUs = 60_000, fixedUs = 60_001) { true })
    }

    @Test fun `the first frame after the swap must hold the original's bytes`() {
        assertEquals(Refusal.FRAME_BYTES, FrameSwapRules.frameRefusal(400, swapFrames = 400, originalUs = 1, fixedUs = 1) { false })
    }

    @Test fun `one second that lost its sound is refused`() {
        val pcm = levels(listOf(0.1, 0.1, 0.1))
        assertEquals(Refusal.LEVEL, FrameSwapRules.levelRefusal(pcm, pcm, levels(listOf(0.1, 0.04, 0.1))))
        assertEquals("a second that is not there", Refusal.LEVEL, FrameSwapRules.levelRefusal(pcm, pcm, levels(listOf(0.1, 0.1))))
    }

    @Test fun `speech that starts in the last 40 ms of a quiet second may be heard in the next one`() {
        // One quiet second whose last 1,920 samples are speech, then a second of speech.
        val speech = pcm(List(RATE * 2) { if (it < RATE - 1_920) 0.0 else 0.1 })
        val heard = realLevels(late = FrameSwapRules.DECODER_LATE_SAMPLES).apply { accept(speech, speech.size) }
        assertNull(levelRefusal(speech, heard))
    }

    @Test fun `a second that is really 10 dB too quiet or too loud is refused, late decoder or not`() {
        val speech = pcm(List(RATE * 2) { 0.1 })
        for (late in listOf(0, FrameSwapRules.DECODER_LATE_SAMPLES)) for (amplitude in listOf(0.0316, 0.316)) {
            val wrong = pcm(List(RATE * 2) { if (it < RATE) 0.1 else amplitude })
            val heard = realLevels(late).apply { accept(wrong, wrong.size) }
            assertEquals("late=$late amplitude=$amplitude", Refusal.LEVEL, levelRefusal(speech, heard))
        }
    }

    // Boundaries: what must NOT be refused, and what cannot be read.

    @Test fun `an opening that heard more than the swap is taken`() {
        assertNull(FrameSwapRules.refusal(opus, opus, openingFrames = 650, swapFrames = 400))
        assertNull(FrameSwapRules.writtenRefusal(written = 700, openingFrames = 650, swapFrames = 400))
        assertNull(FrameSwapRules.writtenRefusal(written = 700, openingFrames = 700, swapFrames = 700))
    }

    @Test fun `fewer frames written than were to be swapped is refused`() {
        assertEquals(Refusal.FRAME_COUNT, FrameSwapRules.writtenRefusal(written = 399, openingFrames = 400, swapFrames = 400))
    }

    @Test fun `a frame inside the swap may hold other bytes`() {
        assertNull(FrameSwapRules.frameRefusal(399, swapFrames = 400, originalUs = 1, fixedUs = 1) { false })
        assertNull(FrameSwapRules.containerRefusal(container, container.copy()))
    }

    @Test fun `a quiet second and a level within 6 dB are not refused`() {
        val pcm = levels(listOf(0.1, 0.0001))
        assertNull(FrameSwapRules.levelRefusal(pcm, pcm, levels(listOf(0.12, 0.01))))
    }

    @Test fun `no audio to compare with is refused`() {
        assertEquals(Refusal.LEVEL, FrameSwapRules.levelRefusal(levels(emptyList()), levels(emptyList()), levels(listOf(0.1))))
    }

    @Test fun `an Ogg file cut off before its first audio page has no first time`() {
        val file = OggPages.file(granules = emptyList())
        assertNull(FrameSwapRules.firstAudioGranule(Mp4BoxWalk.of(file)))
        assertNull(FrameSwapRules.writtenTimes(Codec.OPUS, longArrayOf(0), firstGranule = null))
        assertNull(FrameSwapRules.writtenTimes(Codec.OPUS, longArrayOf(0), firstGranule = -1))
    }

    /** One second of steady sound per entry, at that amplitude (1.0 = full scale). */
    private fun levels(amplitudes: List<Double>) = SecondLevels(samplesPerSecond = 100, maxSamples = 1_000).apply {
        amplitudes.forEach { amplitude ->
            val second = pcm(List(100) { amplitude })
            accept(second, second.size)
        }
    }

    private fun realLevels(late: Int) = SecondLevels(RATE, maxSamples = RATE * 2L, lateSamples = late)

    /** The verdict on two seconds of mono [speech] at the real rate, as [FrameSwap] asks for it. */
    private fun levelRefusal(speech: ByteArray, heard: SecondLevels): Refusal? = FrameSwapRules.levelRefusal(
        realLevels(late = 0).apply { accept(speech, speech.size) },
        realLevels(late = FrameSwapRules.DECODER_LATE_SAMPLES).apply { accept(speech, speech.size) },
        heard,
    )

    private fun pcm(amplitudes: List<Double>): ByteArray = ByteArray(amplitudes.size * 2) { i ->
        val value = (amplitudes[i / 2] * 32_768).toInt()
        if (i % 2 == 0) value.toByte() else (value shr 8).toByte()
    }

    private companion object {
        const val RATE = FrameSwapRules.SAMPLE_RATE
    }
}
