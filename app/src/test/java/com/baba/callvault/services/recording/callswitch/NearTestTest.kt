/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random

/** G02-D3 (#393, R1-M5, F5): the near test, its lag search, and every route that must answer UNKNOWN. */
class NearTestTest {
    private val ok = CallRoute.EARPIECE_OR_HEADSET

    /** A speech-like envelope: bursts of random length and level, 0 between. 400 hops = 8 s. */
    private fun speech(seed: Long, hops: Int = 400): IntArray {
        val rnd = Random(seed); val v = IntArray(hops); var i = 0
        while (i < hops) {
            val len = 8 + rnd.nextInt(30); val level = 60 + rnd.nextInt(180); val gap = 5 + rnd.nextInt(20)
            for (j in i until minOf(hops, i + len)) v[j] = (level + rnd.nextInt(20)).coerceAtMost(255)
            i += len + gap
        }
        return v
    }

    private fun delayed(v: IntArray, hops: Int) = IntArray(v.size) { i -> if (i - hops >= 0) v[i - hops] else 0 }

    @Test fun `a far envelope delayed 180 ms is found at lag 180 with r above the far bound`() {
        val far = speech(1)
        val r = NearTest.run(Envelope(0, far), Envelope(0, delayed(far, 9)), ok)
        r as NearResult.LiveIsFar
        assertEquals(180, r.lagMs); assertTrue(r.r >= SwitchThresholds.NEAR_R_FAR)
    }

    @Test fun `the sub-hop lag is refined for the log by interpolation`() {
        val far = speech(1)
        val lag = NearTest.refinedLagMs(Envelope(0, far), Envelope(0, delayed(far, 9)))!!
        assertEquals(180.0, lag, 10.0)
    }

    @Test fun `a live channel with no relation to the far side is the near side`() {
        val far = speech(2)
        val rnd = Random(9); val live = IntArray(far.size) { rnd.nextInt(4) } // near side: only a faint, unrelated hiss while the far side talks
        val r = NearTest.run(Envelope(0, far), Envelope(0, live), ok)
        assertTrue(r is NearResult.LiveIsNear && r.r <= SwitchThresholds.NEAR_R_NEAR)
    }

    @Test fun `a silent live channel has no variance and reads as near, never as far`() {
        val far = speech(3)
        val r = NearTest.run(Envelope(0, far), Envelope(0, IntArray(far.size)), ok)
        assertTrue(r is NearResult.LiveIsNear)
    }

    @Test fun `a best lag on the edge of the range is unsure`() {
        val far = speech(4)
        val r = NearTest.run(Envelope(0, far), Envelope(0, delayed(far, 15)), ok) // 300 ms
        assertTrue(r is NearResult.Unsure && r.why == "LAG_AT_EDGE")
        val r2 = NearTest.run(Envelope(0, far), Envelope(0, delayed(far, 20)), ok) // beyond the range
        assertTrue(r2 !is NearResult.LiveIsFar)
    }

    @Test fun `a speaker route or an unreadable route answers UNKNOWN whatever the numbers say`() {
        val far = speech(1); val same = Envelope(0, far)
        assertTrue(NearTest.run(same, same, CallRoute.SPEAKER) is NearResult.Unknown)
        assertTrue(NearTest.run(same, same, CallRoute.UNREADABLE) is NearResult.Unknown)
    }

    @Test fun `under 2 s of sink sound is unsure`() {
        val few = IntArray(400); for (i in 0 until 50) few[i] = 200 // 1 s
        val r = NearTest.run(Envelope(0, few), Envelope(0, few), ok)
        assertTrue(r is NearResult.Unsure && r.why == "LITTLE_SOUND")
    }

    @Test fun `two envelopes that start at different times are aligned by their time stamps`() {
        val far = speech(5)
        // the live channel's window starts 100 ms after the sink's and carries the same audio: lag must still read as 0.
        val live = far.copyOfRange(5, far.size)
        val r = NearTest.run(Envelope(0, far), Envelope(100, live), ok)
        r as NearResult.LiveIsFar
        assertEquals(0, r.lagMs)
    }

    @Test fun `the envelope of pcm has one value per hop, windows of 100 ms`() {
        val pcm = ShortArray(48_000) { if (it in 12_000..13_000) 12_800 else 0 }
        val e = Envelope.fromPcm(pcm, 48_000, 1_000)
        assertEquals((48_000 - 4_800) / 960 + 1, e.values.size)
        assertEquals(100, e.values[(12_000 / 960)]) // 12800 >> 7
        assertEquals(1_000L, e.startMs)
    }

    @Test fun `hex round trips and a malformed hex is null`() {
        val e = Envelope(0, intArrayOf(0, 15, 255))
        assertEquals("000fff", Envelope.toHex(e)); assertEquals(listOf(0, 15, 255), Envelope.fromHex("000fff", 0)!!.values.toList())
        assertNull(Envelope.fromHex("0f1", 0)); assertNull(Envelope.fromHex("zz", 0))
    }
}
