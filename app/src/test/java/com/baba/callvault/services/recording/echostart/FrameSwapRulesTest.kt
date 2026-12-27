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

    @Test fun `an AAC frame's time is its index on the 1024 grid, to the nearest microsecond`() {
        assertEquals(listOf(0L, 21_333L, 42_667L, 64_000L), (0..3).map { FrameSwapRules.frameTimeUs(it, 1024, 0) })
    }

    @Test fun `a negative first time moves every frame, so the edit list is made again`() {
        val first = FrameSwapRules.firstTimeUs(Codec.AAC, firstSampleUs = -21_333, firstGranule = null)
        assertEquals(-21_333L, first)
    }

    @Test fun `the Opus first time turns back into the same granule when the writer cuts its fraction off`() {
        for (granule in 0L..960L) {
            val us = FrameSwapRules.firstTimeUs(Codec.OPUS, firstSampleUs = 0, firstGranule = granule)!!
            assertEquals(granule, us * 48_000 / 1_000_000)
        }
    }

    @Test fun `the first audio granule comes from the third page`() {
        val file = OggPages.file(granules = listOf(0x0102030405L, 7L))
        assertEquals(0x0102030405L, FrameSwapRules.firstAudioGranule(Mp4BoxWalk.of(file)))
    }

    @Test fun `the opening gives the first frames and the original goes on from the same frame`() {
        assertEquals(
            listOf(Stretch(fromOpening = true, skip = 0, count = 400), Stretch(fromOpening = false, skip = 400, count = 300)),
            FrameSwapRules.stretches(originalFrames = 700, swapFrames = 400),
        )
    }

    @Test fun `an opening of another codec, rate or channel count is refused`() {
        for (other in listOf(opus.copy(mime = "audio/mp4a-latm"), opus.copy(sampleRate = 44_100), opus.copy(channels = 2))) {
            assertEquals(Refusal.FORMAT, FrameSwapRules.refusal(opus, other, 700, 700, 400))
        }
    }

    @Test fun `an opening with fewer frames than the swap is refused`() {
        assertEquals(Refusal.FRAME_COUNT, FrameSwapRules.refusal(opus, opus, 700, openingFrames = 399, swapFrames = 400))
    }

    @Test fun `swapping every frame needs an opening of exactly as many`() {
        assertEquals(Refusal.FRAME_COUNT, FrameSwapRules.refusal(opus, opus, 700, openingFrames = 701, swapFrames = 700))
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
        assertEquals(Refusal.LEVEL, FrameSwapRules.levelRefusal(pcm, levels(listOf(0.1, 0.04, 0.1))))
        assertEquals("a second that is not there", Refusal.LEVEL, FrameSwapRules.levelRefusal(pcm, levels(listOf(0.1, 0.1))))
    }

    // Boundaries: what must NOT be refused, and what cannot be read.

    @Test fun `an opening that heard more than the swap is taken`() {
        assertNull(FrameSwapRules.refusal(opus, opus, 700, openingFrames = 650, swapFrames = 400))
        assertNull(FrameSwapRules.refusal(opus, opus, 700, openingFrames = 700, swapFrames = 700))
    }

    @Test fun `swapping every frame leaves no stretch of the original`() {
        assertEquals(listOf(Stretch(fromOpening = true, skip = 0, count = 700)), FrameSwapRules.stretches(700, 700))
    }

    @Test fun `a frame inside the swap may hold other bytes`() {
        assertNull(FrameSwapRules.frameRefusal(399, swapFrames = 400, originalUs = 1, fixedUs = 1) { false })
        assertNull(FrameSwapRules.containerRefusal(container, container.copy()))
    }

    @Test fun `a quiet second and a level within 6 dB are not refused`() {
        assertNull(FrameSwapRules.levelRefusal(levels(listOf(0.1, 0.0001)), levels(listOf(0.12, 0.01))))
    }

    @Test fun `no audio to compare with is refused`() {
        assertEquals(Refusal.LEVEL, FrameSwapRules.levelRefusal(levels(emptyList()), levels(listOf(0.1))))
    }

    @Test fun `an Ogg file cut off before its first audio page has no first time`() {
        val file = OggPages.file(granules = emptyList())
        assertNull(FrameSwapRules.firstAudioGranule(Mp4BoxWalk.of(file)))
        assertNull(FrameSwapRules.firstTimeUs(Codec.OPUS, firstSampleUs = 0, firstGranule = null))
        assertNull(FrameSwapRules.firstTimeUs(Codec.OPUS, firstSampleUs = 0, firstGranule = -1))
    }

    /** One second of steady sound per entry, at that amplitude (1.0 = full scale). */
    private fun levels(amplitudes: List<Double>) = SecondLevels(samplesPerSecond = 100, maxSamples = 1_000).apply {
        amplitudes.forEach { amplitude ->
            val value = (amplitude * 32_768).toInt()
            val pcm = ByteArray(200) { i -> if (i % 2 == 0) value.toByte() else (value shr 8).toByte() }
            accept(pcm, pcm.size)
        }
    }
}
