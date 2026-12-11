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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** G02-D3 (#393, slice e): the per-span verdict (H1) and the same-channel guarantee (R1-2). */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class SourceSpansTest {

    private fun span(from: Long, to: Long, far: SideSource, farZero: Long = 0, nearZero: Long = 0, readable: Boolean = true) =
        SourceSpan(from, to, SideSource.VC_CH0, far, NearBasis.MAP, farZero, nearZero, readable)

    // ---- SegmentVerdictTest (H1) ----

    @Test fun `two spans, voice call then sink, with the sink far at zero for its last 10 minutes, fail the call`() {
        val v = SegmentVerdict.judge(listOf(span(0, 60_000, SideSource.VC_CH1), span(60_000, 1_000_000, SideSource.SINK, farZero = 600_000)))
        v as SegmentVerdict.Failed
        assertEquals(1, v.index); assertEquals(SegmentVerdict.Side.FAR, v.side)
    }

    @Test fun `the worst span wins and a good span elsewhere does not rescue the call`() {
        val v = SegmentVerdict.judge(listOf(span(0, 10, SideSource.VC_CH1, farZero = 25_000), span(10, 20, SideSource.SINK, farZero = 90_000), span(20, 30, SideSource.VC_CH1)))
        v as SegmentVerdict.Failed
        assertEquals(1, v.index); assertEquals(90_000L, v.ms)
    }

    @Test fun `a run shorter than the declaration time passes and the gap windows are already out of the run`() {
        assertEquals(SegmentVerdict.Ok, SegmentVerdict.judge(listOf(span(0, 100_000, SideSource.SINK, farZero = 19_999))))
    }

    @Test fun `a span whose far side could not be read is UNKNOWN, never OK`() {
        val v = SegmentVerdict.judge(listOf(span(0, 10, SideSource.VC_CH1), span(10, 20, SideSource.SINK, readable = false)))
        assertTrue(v is SegmentVerdict.Unknown && v.index == 1)
    }

    @Test fun `a failure outranks an unknown span`() {
        assertTrue(SegmentVerdict.judge(listOf(span(0, 10, SideSource.SINK, readable = false), span(10, 20, SideSource.VC_CH1, farZero = 30_000))) is SegmentVerdict.Failed)
    }

    @Test fun `a near side that is silent without mute for the declaration time fails its own span`() {
        val v = SegmentVerdict.judge(listOf(span(0, 100, SideSource.VC_CH1, nearZero = 21_000))) as SegmentVerdict.Failed
        assertEquals(SegmentVerdict.Side.NEAR, v.side)
    }

    @Test fun `no spans is OK (a call that never changed source keeps today's verdict path)`() {
        assertEquals(SegmentVerdict.Ok, SegmentVerdict.judge(emptyList()))
    }

    @Test fun `sources json carries from, to, near, far and the basis`() {
        val a = SourceSpan.toJson(listOf(span(0, 5_000, SideSource.SINK)))
        assertEquals(1, a.length())
        val o = a.getJSONObject(0)
        assertEquals("SINK", o.getString("far")); assertEquals("VC_CH0", o.getString("near")); assertEquals("MAP", o.getString("near_source")); assertEquals(5_000L, o.getLong("to_ms"))
    }

    // ---- ChannelInvariantTest (H1): the near samples never move ----

    private val NEAR = 100.toShort(); private val VCFAR = 200.toShort(); private val SINK = 300.toShort(); private val MIC = 400.toShort()

    private fun vc(nearCh: Int, n: Int = 8) = ShortArray(n * 2) { if (it % 2 == nearCh) NEAR else VCFAR }

    @Test fun `for map A and map B every selector keeps the near samples on the same channel, frame exact`() {
        for (nearCh in 0..1) {
            val farCh = 1 - nearCh
            val input = vc(nearCh)
            val sink = ShortArray(8) { SINK }
            val k1 = CompositeFrames.compose(input, nearCh, FarChoice.SINK, sink, null)           // K1 / K2 forward
            val back = CompositeFrames.compose(input, nearCh, FarChoice.VC_FAR, null, null)       // K2 back
            val k3 = CompositeFrames.compose(input, nearCh, FarChoice.SINK, sink, ShortArray(8) { MIC }) // K3
            for (f in 0 until 8) {
                assertEquals("map $nearCh: forward keeps near", NEAR, k1[f * 2 + nearCh]); assertEquals(SINK, k1[f * 2 + farCh])
                assertEquals("back", NEAR, back[f * 2 + nearCh]); assertEquals(VCFAR, back[f * 2 + farCh])
                assertEquals("K3 writes the mic into the SAME near position", MIC, k3[f * 2 + nearCh]); assertEquals(SINK, k3[f * 2 + farCh])
            }
        }
    }

    @Test fun `a sink that has no frame for a slot gives zeros on the far channel and never touches the near one`() {
        val out = CompositeFrames.compose(vc(0), 0, FarChoice.SINK, ShortArray(3) { SINK }, null)
        assertEquals(0.toShort(), out[3 * 2 + 1]); assertEquals(NEAR, out[7 * 2 + 0]); assertEquals(SINK, out[2 * 2 + 1])
    }

    @Test fun `the input is never modified in place`() {
        val input = vc(1); val copy = input.copyOf()
        CompositeFrames.compose(input, 1, FarChoice.SINK, ShortArray(8) { SINK }, ShortArray(8) { MIC })
        assertTrue(input.contentEquals(copy))
    }
}
