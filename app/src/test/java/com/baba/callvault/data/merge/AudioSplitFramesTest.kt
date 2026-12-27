/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.media.MediaFormat
import com.baba.callvault.data.merge.FakeTrack.Frame
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.RandomAccessFile

/**
 * The un-merge writes what it wrote before its loop moved into [FrameCopy] (BabApps #698, D21): the cut's own frames, timed from
 * zero. `MergeRoundTripTest` proves the same on a device with real codecs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioSplitFramesTest {

    @get:Rule val folder = TemporaryFolder()

    @After fun tearDown() = unmockkAll()

    private fun merged(frames: Int) = FakeTrack(
        MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 1),
        List(frames) { Frame(it, 500L + it * 21_333L) },
    )

    private fun split(track: FakeTrack, cut: AudioSplit.Cut): List<Frame> {
        mockkObject(MergeFormat)
        every { MergeFormat.openAudio(any()) } answers { track.extractor() to track.format }
        val written = FakeTrack.captureMuxers()
        RandomAccessFile(folder.newFile(), "rw").use { AudioSplit.split(it.fd, listOf(cut), listOf(it.fd)) }
        return written
    }

    @Test fun `a part holds its own frames, timed from zero`() {
        val written = split(merged(10), AudioSplit.Cut(frameStart = 3, frameCount = 4, encoderDelayUs = 0, encoderPaddingUs = 0))

        assertEquals(List(4) { Frame(3 + it, it * 21_333L) }, written)
    }

    @Test fun `a part that runs past the end of the merge fails`() {
        assertThrows(IllegalStateException::class.java) {
            split(merged(5), AudioSplit.Cut(frameStart = 3, frameCount = 4, encoderDelayUs = 0, encoderPaddingUs = 0))
        }
    }
}
