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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review C117, fix round: a capture rebuilt at another sample rate is resampled to the first one, so the rest of the call is
 * neither at the wrong speed nor dropped.
 */
class PcmResamplerTest {

    private fun pcm(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, s -> out[i * 2] = (s and 0xFF).toByte(); out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte() }
        return out
    }

    private fun samples(b: ByteArray): List<Int> = (0 until b.size / 2).map { ((b[it * 2].toInt() and 0xFF) or (b[it * 2 + 1].toInt() shl 8)).toShort().toInt() }

    @Test
    fun `the same rate passes the audio through unchanged`() {
        val src = pcm(1, 2, 3, 4)
        assertArrayEquals(src, PcmResampler(1, 16_000, 16_000).process(src, src.size))
    }

    @Test
    fun `doubling the rate interpolates between samples`() {
        val out = PcmResampler(1, 8_000, 16_000).process(pcm(0, 100, 200, 300), 8)
        assertEquals(listOf(0, 50, 100, 150, 200, 250), samples(out))
    }

    @Test
    fun `a third of the rate keeps a constant signal constant and a third of the length`() {
        val out = PcmResampler(1, 48_000, 16_000).process(pcm(*IntArray(4_800) { 1_000 }), 9_600)
        val s = samples(out)
        assertTrue(s.size in 1_598..1_600)
        assertTrue(s.all { it == 1_000 })
    }

    @Test
    fun `one second in is one second out for every ratio, within the frames held back`() {
        for ((from, to) in listOf(8_000 to 48_000, 48_000 to 8_000, 44_100 to 48_000, 16_000 to 48_000)) {
            val r = PcmResampler(1, from, to)
            val out = r.process(ByteArray(from * 2), from * 2)
            assertTrue("$from->$to gave ${out.size / 2}", Math.abs(out.size / 2 - to) <= to / from + 2) // the last source frame waits for the next chunk
        }
    }

    @Test
    fun `chunk boundaries do not change the result`() {
        val src = pcm(*IntArray(1_000) { (it * 37) % 2_000 - 1_000 })
        val whole = PcmResampler(1, 44_100, 48_000).process(src, src.size)
        val r = PcmResampler(1, 44_100, 48_000)
        val pieces = ByteArrayOutputStream()
        var i = 0
        while (i < src.size) { val n = minOf(14, src.size - i); pieces.write(r.process(src.copyOfRange(i, i + n), n)); i += n }
        assertArrayEquals(whole, pieces.toByteArray())
    }

    @Test
    fun `stereo channels are resampled independently`() {
        // L ramps, R constant
        val out = PcmResampler(2, 8_000, 16_000).process(pcm(0, 7, 100, 7, 200, 7), 12)
        val s = samples(out)
        assertEquals(listOf(0, 7, 50, 7, 100, 7, 150, 7), s)
    }

    @Test
    fun `the relay converts rate and channels together`() {
        val out = ByteArrayOutputStream()
        val relay = PcmChannelRelay(ByteArrayInputStream(pcm(0, 100, 200, 300)), out, 1, 2, fromRate = 8_000, toRate = 16_000)
        relay.start()
        assertTrue(relay.awaitDone(5_000))
        // mono 8 kHz -> stereo 16 kHz: 6 frames, each duplicated
        assertEquals(listOf(0, 0, 50, 50, 100, 100, 150, 150, 200, 200, 250, 250), samples(out.toByteArray()))
    }
}
