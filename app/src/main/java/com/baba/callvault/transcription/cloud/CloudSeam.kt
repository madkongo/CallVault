/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import com.baba.callvault.transcription.ChunkPlan
import com.baba.callvault.transcription.TranscriptSegment

/**
 * Joins the passes of a cloud transcription so the seam has neither a cut word nor a repeated one.
 *
 * [ChunkPlan.stitch] keeps any segment that straddles the seam, from both sides. That suits whisper.cpp
 * on the phone, which sees the run-up and the chunk as one continuous decode; a cloud service hears each
 * pass as a separate file, so the last segment of pass N is cut off at the chunk end ("…לוינטר כ") and
 * pass N+1 says it again ("לוינטר כבר היום…") — measured on the OP9, 2026-10-29: pass 1 ended
 * 294180–300020, pass 2 began 299193–300952.
 *
 * So, at each seam (G10 §5.3, #319):
 *  - first, a shared pause: a pass-N segment end `e` inside the overlap (`[N+1 actual start, N end − EDGE_MS]`) that
 *    pass N+1 also starts a segment at (`s` in `[e − PARTNER_BEFORE_MS, e + PARTNER_AFTER_MS]`, the earliest such `s`,
 *    L3). The latest such `e` wins: pass N is kept through `e`, pass N+1 is taken from `s`. Both passes heard the same
 *    pause, so nothing is repeated and nothing is dropped, whatever each one made of the words around it;
 *  - with no shared pause, the earlier rule, unchanged:
 *     1. a segment of pass N that runs to the end of its audio (within [EDGE_MS]) was cut, and is dropped — but only
 *        when the next pass has words to replace it;
 *     2. pass N+1 starts early, by [CLOUD_OVERLAP_MS] of run-up, so it hears that dropped segment whole;
 *     3. of pass N+1, only segments whose middle lies after the last kept segment are taken.
 *
 * Each pass's segments are taken in start order (ties keep the service's order). Pure arithmetic, so the seam rule is
 * tested with the measured numbers.
 */
object CloudSeam {

    /**
     * Run-up for a cloud pass. Longer than on the phone (10 s): whisper's segments run up to 30 s, and
     * the run-up must hold the whole of a segment rule 1 dropped, or its start would be lost.
     */
    const val CLOUD_OVERLAP_MS = 30_000L

    /** How close to the end of a pass a segment must reach to count as cut off. */
    const val EDGE_MS = 1_000L

    /** How far before a pass-N end the matching pass-N+1 start may lie (the two passes time a pause a little apart). */
    const val PARTNER_BEFORE_MS = 500L

    /** How far after a pass-N end the matching pass-N+1 start may lie. */
    const val PARTNER_AFTER_MS = 1_500L

    /** One pass's segments, already on the call's timeline, and the chunk they came from (its real start in decodeFromMs). */
    data class Pass(val chunk: ChunkPlan.Chunk, val segments: List<TranscriptSegment>)

    /** The joined segments, and how many seams were cut at a shared pause ([agreed]) out of [total]. */
    data class Joined(val segments: List<TranscriptSegment>, val agreed: Int, val total: Int)

    fun join(passes: List<Pass>): List<TranscriptSegment> = joinCounted(passes).segments

    fun joinCounted(passes: List<Pass>): Joined {
        val result = mutableListOf<TranscriptSegment>()
        var previous: ChunkPlan.Chunk? = null
        // Where the previous pass's own segments begin in [result]: only those can be a seam candidate.
        var previousFrom = 0
        var agreed = 0
        var total = 0
        for (pass in passes) {
            val prior = previous
            val segments = pass.segments.sortedBy { it.startMs } // stable: ties keep the service's order
            if (prior == null) {
                previousFrom = result.size
                result += segments
            } else if (segments.isNotEmpty()) {
                total++
                val cut = sharedPause(result, previousFrom, prior, pass.chunk.decodeFromMs, segments)
                if (cut != null) {
                    agreed++
                    // Keep pass N through e (its segments that end after e are what pass N+1 heard from s on).
                    val kept = result.subList(previousFrom, result.size).filter { it.endMs <= cut.endMs }
                    while (result.size > previousFrom) result.removeAt(result.lastIndex)
                    result += kept
                    previousFrom = result.size
                    result += segments.subList(cut.partnerIndex, segments.size)
                } else {
                    // Rule 1: the previous pass's tail was cut at its end; this pass heard it whole.
                    while (result.isNotEmpty() && prior.endMs > 0 && result.last().endMs >= prior.endMs - EDGE_MS) {
                        result.removeAt(result.lastIndex)
                    }
                    // Rule 3: of this pass, only what follows what is already kept.
                    val cutoff = result.lastOrNull()?.endMs ?: Long.MIN_VALUE
                    previousFrom = result.size
                    result += segments.filter { (it.startMs + it.endMs) / 2 >= cutoff }
                }
            } else {
                previousFrom = result.size
            }
            previous = pass.chunk
        }
        return Joined(result, agreed, total)
    }

    private class Cut(val endMs: Long, val partnerIndex: Int)

    /** The latest pass-N end inside the overlap that pass N+1 also starts at; null when there is none. */
    private fun sharedPause(
        result: List<TranscriptSegment>,
        previousFrom: Int,
        prior: ChunkPlan.Chunk,
        nextActualFromMs: Long,
        next: List<TranscriptSegment>,
    ): Cut? {
        if (prior.endMs <= 0L) return null
        val candidates = result.subList(previousFrom, result.size)
            .map { it.endMs }
            .filter { it in nextActualFromMs..(prior.endMs - EDGE_MS) }
            .sortedDescending()
        for (end in candidates) {
            // [next] is in start order, so the first start in the window is the earliest partner (L3).
            val partner = next.indexOfFirst { it.startMs in (end - PARTNER_BEFORE_MS)..(end + PARTNER_AFTER_MS) }
            if (partner >= 0) return Cut(end, partner)
        }
        return null
    }
}
