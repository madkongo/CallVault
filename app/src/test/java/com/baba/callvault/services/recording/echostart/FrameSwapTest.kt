/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.echostart

import android.media.MediaFormat
import com.baba.callvault.data.merge.FakeTrack
import com.baba.callvault.data.merge.FakeTrack.Frame
import com.baba.callvault.data.merge.MergeFormat
import com.baba.callvault.services.recording.ScrcpyLevelDecode
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Refusal
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer

/**
 * [FrameSwap] over fake tracks (BabApps #698): which frames land in the new file, at what times, and what the read-back refuses.
 * Real codecs and containers are `FrameSwapRoundTripTest`'s job, on a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FrameSwapTest {

    @get:Rule val folder = TemporaryFolder()

    @After fun tearDown() = unmockkAll()

    private fun format(mime: String, csd: Int = 1, channels: Int = 1) = MediaFormat.createAudioFormat(mime, 48_000, channels).apply {
        setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(csd.toByte())))
        setLong(MediaFormat.KEY_DURATION, 1_000_000L)
    }

    /** Files in the order [FrameSwap] opens them; the opening is counted first. */
    private fun open(vararg tracks: FakeTrack, frames: List<Int> = emptyList()) {
        mockkObject(MergeFormat)
        val opened = tracks.toMutableList()
        every { MergeFormat.openAudio(any()) } answers { opened.removeAt(0).let { it.extractor() to it.format } }
        if (frames.isNotEmpty()) every { MergeFormat.frameCount(any()) } returnsMany frames
    }

    @Test fun `an AAC opening is swapped in and every frame keeps the original's own time`() {
        val times = listOf(-21_333L, 41_333L, 61_333L, 81_333L, 102_666L, 124_000L)
        val original = FakeTrack(format(AAC), times.mapIndexed(::Frame))
        val opening = FakeTrack(format(AAC), List(4) { Frame(100 + it, it * 21_333L) })
        open(original, opening, original, frames = listOf(4))
        val written = FakeTrack.captureMuxers()

        assertNull(FrameSwap.write(folder.newFile(), folder.newFile(), swapFrames = 3, fixed = folder.newFile()))

        assertEquals(
            listOf(Frame(100, -21_333), Frame(101, 41_333), Frame(102, 61_333), Frame(3, 81_333), Frame(4, 102_666), Frame(5, 124_000)),
            written,
        )
    }

    @Test fun `Opus times come from the first page and not from the times read back`() {
        val asRead = listOf(0L, 13_500L, 33_500L)
        val original = FakeTrack(format(OPUS), asRead.mapIndexed(::Frame))
        val opening = FakeTrack(format(OPUS), asRead.mapIndexed { i, us -> Frame(100 + i, us) })
        open(original, opening, original, frames = listOf(3))
        val written = FakeTrack.captureMuxers()
        val file = folder.newFile().apply { writeBytes(OggPages.file(listOf(0L, 960L, 1920L))) }

        assertNull(FrameSwap.write(file, folder.newFile(), swapFrames = 1, fixed = folder.newFile()))

        assertEquals(listOf(Frame(100, 0), Frame(1, 20_000), Frame(2, 40_000)), written)
    }

    @Test fun `an opening with other codec data writes nothing`() {
        open(FakeTrack(format(AAC), frames(4)), FakeTrack(format(AAC, csd = 2), frames(4)), frames = listOf(4))
        val written = FakeTrack.captureMuxers()

        assertEquals(Refusal.CODEC_DATA, FrameSwap.write(folder.newFile(), folder.newFile(), 2, folder.newFile()))
        assertTrue(written.isEmpty())
    }

    @Test fun `the read-back refuses a changed frame after the swap and a missing last frame`() {
        val changed = frames(4).map { if (it.name == 3) it.copy(name = 9) else it }
        assertEquals(Refusal.FRAME_BYTES, check(frames(4), changed))
        assertEquals(Refusal.FRAME_COUNT, check(frames(4), frames(3)))
    }

    @Test fun `only the opening is counted, a long recording is not walked for it`() {
        val original = FakeTrack(format(AAC), frames(6))
        open(original, FakeTrack(format(AAC), frames(4)), original, frames = listOf(4))
        val written = FakeTrack.captureMuxers()

        assertNull(FrameSwap.write(folder.newFile(), folder.newFile(), 3, folder.newFile()))

        assertEquals("to its last frame all the same", 6, written.size)
        verify(exactly = 1) { MergeFormat.frameCount(any()) }
    }

    @Test fun `a swap longer than the recording writes nothing`() {
        val original = FakeTrack(format(AAC), frames(3))
        open(original, FakeTrack(format(AAC), frames(4)), original, frames = listOf(4))
        val written = FakeTrack.captureMuxers()

        assertEquals(Refusal.FRAME_COUNT, FrameSwap.write(folder.newFile(), folder.newFile(), 4, folder.newFile()))
        assertTrue(written.isEmpty())
    }

    @Test fun `every frame may be swapped, by an opening of exactly as many`() {
        val original = FakeTrack(format(AAC), frames(4))
        val written = FakeTrack.captureMuxers()
        fun swapAll(openingFrames: Int): Refusal? {
            open(original, FakeTrack(format(AAC), List(openingFrames) { Frame(100 + it, 0) }), original, frames = listOf(openingFrames))
            return FrameSwap.write(folder.newFile(), folder.newFile(), 4, folder.newFile())
        }
        assertNull(swapAll(4))
        assertEquals(listOf(100, 101, 102, 103), written.map { it.name })
        assertEquals(Refusal.FRAME_COUNT, swapAll(5))
    }

    @Test fun `the original is only read`() {
        val original: File = folder.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val track = FakeTrack(format(AAC), frames(4))
        open(track, track, track, frames = listOf(4))
        FakeTrack.captureMuxers()

        FrameSwap.write(original, folder.newFile(), 2, folder.newFile())

        assertArrayEquals(byteArrayOf(1, 2, 3), original.readBytes())
    }

    @Test fun `the read-back takes a stereo decoder that is 2,048 samples late and refuses one that is too quiet`() {
        // Two channels, two seconds: silence, then speech from 40 ms before the end of the first one.
        val speech = pcm(List(RATE * 2) { if (it < RATE - 1_920) 0 else 3_000 })
        val late = ByteArray(2_048 * 4) + speech
        assertNull(checkStereo(speech, late))
        assertEquals(Refusal.LEVEL, checkStereo(speech, ByteArray(2_048 * 4) + pcm(List(RATE * 2) { if (it < RATE - 1_920) 0 else 900 })))
    }

    private fun checkStereo(speech: ByteArray, decoded: ByteArray, goOn: () -> Unit = {}): Refusal? {
        val track = FakeTrack(format(AAC, channels = 2), frames(100))
        open(track, track)
        mockkObject(ScrcpyLevelDecode)
        val decoder = mockk<ScrcpyLevelDecode.MediaSource>()
        every { decoder.next() } returnsMany decoded.toList().chunked(3_840) { it.toByteArray() } + null
        justRun { decoder.close() }
        every { ScrcpyLevelDecode.openFile(any()) } returns decoder
        return FrameSwap.check(folder.newFile(), folder.newFile(), swapFrames = 94, pcm = folder.newFile().apply { writeBytes(speech) }, goOn = goOn)
    }

    /** Two equal channels of PCM-16 from one value per frame. */
    private fun pcm(values: List<Int>): ByteArray = ByteArray(values.size * 4) { i ->
        if (i % 2 == 0) values[i / 4].toByte() else (values[i / 4] shr 8).toByte()
    }

    private fun check(original: List<Frame>, fixed: List<Frame>): Refusal? {
        open(FakeTrack(format(AAC), original), FakeTrack(format(AAC), fixed))
        return FrameSwap.check(folder.newFile(), folder.newFile(), swapFrames = 2, pcm = folder.newFile())
    }

    private fun frames(count: Int) = List(count) { Frame(it, it * 21_333L) }

    private companion object {
        const val AAC = "audio/mp4a-latm"
        const val OPUS = "audio/opus"
        const val RATE = 48_000
    }

    private class Stop : Exception()

    @Test fun `the copy asks whether to go on every 500 frames, and stops when told to`() {
        val original = FakeTrack(format(AAC), frames(1_200))
        open(original, FakeTrack(format(AAC), frames(4)), original, frames = listOf(4))
        val written = FakeTrack.captureMuxers()
        var asked = 0
        val stopped = runCatching { FrameSwap.write(folder.newFile(), folder.newFile(), 2, folder.newFile()) { if (++asked == 3) throw Stop() } }
        assertTrue("${stopped.exceptionOrNull()}", stopped.exceptionOrNull() is Stop)
        assertEquals("frames 0, 500 and 1,000", 1_000, written.size)
    }

    @Test fun `the frame by frame read-back asks every 500 frames, and stops when told to`() {
        open(FakeTrack(format(AAC), frames(1_200)), FakeTrack(format(AAC), frames(1_200)))
        var asked = 0
        val stopped = runCatching { FrameSwap.check(folder.newFile(), folder.newFile(), 2, folder.newFile()) { if (++asked == 3) throw Stop() } }
        assertTrue("${stopped.exceptionOrNull()}", stopped.exceptionOrNull() is Stop)
    }

    @Test fun `the level read-back asks once per decoded second`() {
        var asked = 0
        assertNull(checkStereo(pcm(List(RATE * 2) { 3_000 }), pcm(List(RATE * 2) { 3_000 })) { asked++ })
        // Once for the first 500 frames, and once for each of the two seconds.
        assertEquals(3, asked)
    }

    @Test fun `passing over frames lands on the frame asked for, and says when there are too few`() {
        val track = FakeTrack(format(AAC), frames(6)).extractor()
        ScrcpyLevelDecode.run { track.passOver(4) }
        assertEquals(4L * 21_333L, track.sampleTime)
        assertTrue(runCatching { ScrcpyLevelDecode.run { track.passOver(4) } }.exceptionOrNull() is java.io.IOException)
    }
}
