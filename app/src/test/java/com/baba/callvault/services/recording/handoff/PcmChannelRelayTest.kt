/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review C117: a capture rebuilt with another channel count is converted to the first segment's count, so the rest of the
 * call plays at the right speed. (Not "pin the channel count and stop": the maintainer rejected that, 2026-11-08.)
 */
class PcmChannelRelayTest {

    private fun pcm(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, s ->
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun convert(src: ByteArray, from: Int, to: Int): ByteArray {
        val dst = ByteArray(src.size * 2 + 8)
        val n = PcmChannelConverter.convert(src, src.size, from, to, dst)
        return dst.copyOf(n)
    }

    @Test
    fun `mono to stereo duplicates every sample into both channels`() {
        assertArrayEquals(pcm(100, 100, -200, -200), convert(pcm(100, -200), 1, 2))
    }

    @Test
    fun `stereo to mono averages the two channels`() {
        assertArrayEquals(pcm(150, -100), convert(pcm(100, 200, -300, 100), 2, 1))
    }

    @Test
    fun `the same channel count is passed through unchanged`() {
        val src = pcm(1, 2, 3, 4)
        assertArrayEquals(src, convert(src, 2, 2))
    }

    @Test
    fun `a converted stereo capture keeps the length of the call, not double speed`() {
        // 1 second of 48 kHz mono in, 1 second of 48 kHz stereo out: the frame count must be unchanged.
        val mono = ByteArray(48_000 * 2)
        val stereo = convert(mono, 1, 2)
        assertEquals(48_000 * 4, stereo.size)
    }

    @Test
    fun `extreme samples neither clip nor wrap`() {
        assertArrayEquals(pcm(32767, -32768), convert(pcm(32767, 32767, -32768, -32768), 2, 1))
    }

    @Test
    fun `the relay converts a stream whose reads split frames`() {
        val src = pcm(10, 20, 30, 40, 50, 60) // three stereo frames
        val input = PipedInputStream(1024)
        val feeder = PipedOutputStream(input)
        val out = ByteArrayOutputStream()
        val relay = PcmChannelRelay(input, out, fromChannels = 2, toChannels = 1)
        relay.start()
        // write one byte at a time: every frame is split across reads
        src.forEach { feeder.write(it.toInt()); feeder.flush() }
        feeder.close()

        assertTrue("the relay finishes at end of input", relay.awaitDone(5_000))
        assertArrayEquals(pcm(15, 35, 55), out.toByteArray())
    }

    @Test
    fun `a trailing partial frame at end of input is dropped, not written as noise`() {
        val src = pcm(10, 20, 30) + byteArrayOf(7) // one stereo frame and a stray byte
        val out = ByteArrayOutputStream()
        val relay = PcmChannelRelay(ByteArrayInputStream(src), out, 2, 1)
        relay.start()
        assertTrue(relay.awaitDone(5_000))
        assertArrayEquals(pcm(15), out.toByteArray())
    }

    @Test
    fun `a failing output ends the relay instead of spinning`() {
        val failing = object : java.io.OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("encoder gone")
            override fun write(b: ByteArray, off: Int, len: Int) = throw java.io.IOException("encoder gone")
        }
        val relay = PcmChannelRelay(ByteArrayInputStream(pcm(1, 2, 3, 4)), failing, 2, 1)
        relay.start()
        assertTrue(relay.awaitDone(5_000))
    }
}
