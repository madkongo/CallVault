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
import com.baba.callvault.services.recording.echostart.FrameSwapRules.Refusal
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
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

    private fun format(mime: String, csd: Int = 1) = MediaFormat.createAudioFormat(mime, 48_000, 1).apply {
        setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(csd.toByte())))
        setLong(MediaFormat.KEY_DURATION, 1_000_000L)
    }

    /** Files in the order [FrameSwap] opens them; each is counted first, then read. */
    private fun open(vararg tracks: FakeTrack, frames: List<Int> = emptyList()) {
        mockkObject(MergeFormat)
        val opened = tracks.toMutableList()
        every { MergeFormat.openAudio(any()) } answers { opened.removeAt(0).let { it.extractor() to it.format } }
        if (frames.isNotEmpty()) every { MergeFormat.frameCount(any()) } returnsMany frames
    }

    @Test fun `an AAC opening is swapped in and every frame keeps the original's grid`() {
        val original = FakeTrack(format(AAC), List(6) { Frame(it, -21_333L + it * 21_333L) })
        val opening = FakeTrack(format(AAC), List(4) { Frame(100 + it, it * 21_333L) })
        open(original, opening, frames = listOf(6, 4))
        val written = FakeTrack.captureMuxers()

        assertNull(FrameSwap.write(folder.newFile(), folder.newFile(), swapFrames = 3, fixed = folder.newFile()))

        assertEquals(
            listOf(Frame(100, -21_333), Frame(101, 0), Frame(102, 21_334), Frame(3, 42_667), Frame(4, 64_000), Frame(5, 85_334)),
            written,
        )
    }

    @Test fun `Opus times come from the first page and not from the times read back`() {
        val asRead = listOf(0L, 13_500L, 33_500L)
        open(FakeTrack(format(OPUS), asRead.mapIndexed(::Frame)), FakeTrack(format(OPUS), asRead.mapIndexed { i, us -> Frame(100 + i, us) }), frames = listOf(3, 3))
        val written = FakeTrack.captureMuxers()
        val file = folder.newFile().apply { writeBytes(OggPages.file(listOf(0L, 960L, 1920L))) }

        assertNull(FrameSwap.write(file, folder.newFile(), swapFrames = 1, fixed = folder.newFile()))

        assertEquals(listOf(Frame(100, 0), Frame(1, 20_000), Frame(2, 40_000)), written)
    }

    @Test fun `an opening with other codec data writes nothing`() {
        open(FakeTrack(format(AAC), frames(4)), FakeTrack(format(AAC, csd = 2), frames(4)), frames = listOf(4, 4))
        val written = FakeTrack.captureMuxers()

        assertEquals(Refusal.CODEC_DATA, FrameSwap.write(folder.newFile(), folder.newFile(), 2, folder.newFile()))
        assertTrue(written.isEmpty())
    }

    @Test fun `the read-back refuses a changed frame after the swap and a missing last frame`() {
        val changed = frames(4).map { if (it.name == 3) it.copy(name = 9) else it }
        assertEquals(Refusal.FRAME_BYTES, check(frames(4), changed))
        assertEquals(Refusal.FRAME_COUNT, check(frames(4), frames(3)))
    }

    @Test fun `the original is only read`() {
        val original: File = folder.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        open(FakeTrack(format(AAC), frames(4)), FakeTrack(format(AAC), frames(4)), frames = listOf(4, 4))
        FakeTrack.captureMuxers()

        FrameSwap.write(original, folder.newFile(), 2, folder.newFile())

        assertArrayEquals(byteArrayOf(1, 2, 3), original.readBytes())
    }

    private fun check(original: List<Frame>, fixed: List<Frame>): Refusal? {
        open(FakeTrack(format(AAC), original), FakeTrack(format(AAC), fixed))
        return FrameSwap.check(folder.newFile(), folder.newFile(), swapFrames = 2, pcm = folder.newFile())
    }

    private fun frames(count: Int) = List(count) { Frame(it, it * 21_333L) }

    private companion object {
        const val AAC = "audio/mp4a-latm"
        const val OPUS = "audio/opus"
    }
}
