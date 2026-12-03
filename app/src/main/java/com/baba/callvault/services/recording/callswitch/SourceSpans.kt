/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import org.json.JSONArray
import org.json.JSONObject

/** Where one side of a span came from (design r1.1 §4.6): a channel of the voice call, the sink, or the gated microphone. */
enum class SideSource { VC_CH0, VC_CH1, SINK, MIC }

/** How the user's side was identified for the span: the learned map, the in-call inference (never stored), or the microphone. */
enum class NearBasis { MAP, INFERRED, MIC }

/**
 * One stretch of a recording in which neither side changed source (`callvault.sources[]`, beside `gaps[]`). The verdict is judged per span, worst wins.
 * [farLongestZeroMs] and [nearLongestMutedFreeZeroMs] are counted runs: hold, mute (for the far side), and the change's own gap windows are already out.
 */
data class SourceSpan(
    val fromMs: Long,
    val toMs: Long,
    val near: SideSource,
    val far: SideSource,
    val nearBasis: NearBasis,
    val farLongestZeroMs: Long = 0L,
    val nearLongestMutedFreeZeroMs: Long = 0L,
    /** Counted time of this span, or less than the whole when part of it could not be read. */
    val farReadable: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().put("from_ms", fromMs).put("to_ms", toMs).put("near", near.name).put("far", far.name).put("near_source", nearBasis.name)

    companion object {
        fun toJson(spans: List<SourceSpan>): JSONArray = JSONArray().also { a -> spans.forEach { a.put(it.toJson()) } }
    }
}

/** The end verdict of a multi-source file (design §4.6, H1): each span on its own runs, GAP windows out, the worst span wins; "heard anywhere" is not used. */
sealed class SegmentVerdict {
    object Ok : SegmentVerdict()

    /** Span number [index] lost [side] for [ms] counted. */
    class Failed(val index: Int, val side: Side, val ms: Long) : SegmentVerdict()

    /** A span's far side could not be read: not a pass. */
    class Unknown(val index: Int) : SegmentVerdict()

    enum class Side { FAR, NEAR }

    companion object {
        fun judge(spans: List<SourceSpan>, failMs: Long = SwitchThresholds.DECLARE_MS): SegmentVerdict {
            var unknown: Unknown? = null
            var worst: Failed? = null
            spans.forEachIndexed { idx, s ->
                if (!s.farReadable) { if (unknown == null) unknown = Unknown(idx); return@forEachIndexed }
                if (s.farLongestZeroMs >= failMs && (worst == null || s.farLongestZeroMs > worst!!.ms)) worst = Failed(idx, Side.FAR, s.farLongestZeroMs)
                if (s.nearLongestMutedFreeZeroMs >= failMs && (worst == null || s.nearLongestMutedFreeZeroMs > worst!!.ms)) worst = Failed(idx, Side.NEAR, s.nearLongestMutedFreeZeroMs)
            }
            return worst ?: unknown ?: Ok
        }
    }
}

/**
 * Builds one stereo output frame run from the voice call's capture and the chosen far source (design §4.2). The user's side is the voice call's own near
 * channel [nearCh], copied unchanged IN PLACE: no sample of it is ever moved, so the file keeps one channel map for the whole call (H1). Only the far
 * channel changes with the selector. A microphone (K3) is written into the SAME near position.
 */
object CompositeFrames {
    fun compose(vcStereo: ShortArray, nearCh: Int, far: FarChoice, sinkMono: ShortArray?, micMono: ShortArray?): ShortArray {
        require(nearCh == 0 || nearCh == 1) { "nearCh" }
        require(vcStereo.size % 2 == 0)
        val out = vcStereo.copyOf()
        val frames = vcStereo.size / 2
        val farCh = 1 - nearCh
        if (far == FarChoice.SINK) for (f in 0 until frames) out[f * 2 + farCh] = sinkMono?.getOrNull(f) ?: 0
        if (micMono != null) for (f in 0 until frames) out[f * 2 + nearCh] = micMono.getOrNull(f) ?: 0
        return out
    }
}
