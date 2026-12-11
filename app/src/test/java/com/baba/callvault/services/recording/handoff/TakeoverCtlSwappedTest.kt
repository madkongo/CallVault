/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.TakeoverCtl
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D3 (BabApps #393): the `Swapped` control record and the far-only gate re-arm. */
class TakeoverCtlSwappedTest {
    @Test fun `every shape of a Swapped event survives encode and decode`() {
        for (sink in listOf(true, false)) for (ch in 0..1) for (heard in listOf(true, false)) {
            val e = TakeoverCtl.Event.Swapped(12_345L, 480L, sink, ch, heard)
            assertEquals(e, TakeoverCtl.decode(TakeoverCtl.encode(e)))
        }
    }

    @Test fun `a Swapped record with an impossible value is invalid, never guessed`() {
        val good = TakeoverCtl.encode(TakeoverCtl.Event.Swapped(10L, 0L, true, 0, false))
        val badExtra = good.copyOf().also { ByteBuffer.wrap(it).putInt(20, 8) }
        val badGap = good.copyOf().also { ByteBuffer.wrap(it).putLong(12, -1L) }
        assertNull(TakeoverCtl.decode(badExtra)); assertNull(TakeoverCtl.decode(badGap))
    }

    @Test fun `a decoder that meets a Swapped record in a stream yields it whole`() {
        val d = TakeoverCtl.Decoder()
        val e = TakeoverCtl.Event.Swapped(7L, 3L, true, 1, true)
        val bytes = TakeoverCtl.encode(e)
        assertTrue(d.feed(bytes, 10).isEmpty())
        assertEquals(listOf(e), d.feed(bytes.copyOfRange(10, bytes.size), bytes.size - 10))
    }

    private val rate = 48_000
    private fun stereo(ms: Int, l: Int, r: Int): ByteArray {
        val frames = rate * ms / 1000
        val out = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val sl = if ((i / 50) % 2 == 0) l else -l
            val sr = if (((i + 25) / 50) % 2 == 0) r else -r
            out[4 * i] = sl.toByte(); out[4 * i + 1] = (sl shr 8).toByte(); out[4 * i + 2] = sr.toByte(); out[4 * i + 3] = (sr shr 8).toByte()
        }
        return out
    }

    @Test fun `rearmFar judges only the far channel and keeps what the near side proved`() {
        var t = 0L
        val g = BothSidesGate(2, rate, CaptureShape.SEPARATED, { t })
        // near (channel 0) proves itself; far (channel 1) is silent for the first check's time and then the far source swaps
        var pcm = stereo(2_500, 8_000, 0)
        g.accept(pcm, pcm.size, CountState.COUNT); t += 2_500
        g.rearmFar(1, carryHeard = false)
        assertEquals(GateVerdict.Pending, g.verdict())
        // after the re-arm: a far pause is waited out, no fail inside the counted cap, near still carries sound
        pcm = stereo(2_500, 8_000, 0)
        g.accept(pcm, pcm.size, CountState.COUNT); t += 2_500
        assertEquals(GateVerdict.Pending, g.verdict())
        // far sound arrives: the gate passes
        pcm = stereo(2_500, 8_000, 2_000)
        g.accept(pcm, pcm.size, CountState.COUNT); t += 2_500
        assertTrue("both sides heard after the far swap: " + g.verdict(), g.verdict() is GateVerdict.Pass)
    }

    @Test fun `rearmFar with carryHeard counts the far side as heard, so near sound alone then passes`() {
        var t = 0L
        val g = BothSidesGate(2, rate, CaptureShape.SEPARATED, { t })
        val pcm = stereo(2_500, 8_000, 2_000)
        g.accept(pcm, pcm.size, CountState.COUNT); t += 2_500
        g.rearmFar(1, carryHeard = true)
        val more = stereo(3_000, 8_000, 2_000)
        g.accept(more, more.size, CountState.COUNT)
        assertTrue(g.verdict() is GateVerdict.Pass)
    }
}
