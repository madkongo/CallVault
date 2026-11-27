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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The seam between cloud passes, with the numbers measured on the OP9 on 2026-10-29 (9.4-min Hebrew
 * call, Groq): pass 1 ended "…זאת אומרת, לוינטר כ" at 294180–300020, cut at the chunk end, and pass 2
 * began "לוינטר כבר היום, לפי השכרים," at 299193–300952.
 */
class CloudSeamTest {

    private val plan = ChunkPlan.plan(totalMs = 564_000L, overlapMs = CloudSeam.CLOUD_OVERLAP_MS)

    private val before = TranscriptSegment(288_000, 294_180, "ומה שקרה אז")
    private val cutTail = TranscriptSegment(294_180, 300_020, "זאת אומרת, לוינטר כ")
    private val repeatedHead = TranscriptSegment(299_193, 300_952, "לוינטר כבר היום, לפי השכרים,")
    private val after = TranscriptSegment(301_053, 305_000, "וזה הכול")

    @Test
    fun `the plan gives the second pass a thirty-second run-up`() {
        assertEquals(2, plan.size)
        assertEquals(300_000L, plan[0].endMs)
        assertEquals(270_000L, plan[1].decodeFromMs)
        assertEquals(300_000L, plan[1].keepFromMs)
    }

    @Test
    fun `the measured seam keeps no repeated and no cut words`() {
        // Pass 2 with its run-up heard the cut sentence whole, plus a line pass 1 already has.
        val runUpRepeat = TranscriptSegment(285_100, 294_150, "ומה שקרה אז")
        val whole = TranscriptSegment(294_200, 299_150, "זאת אומרת,")
        val joined = CloudSeam.join(
            listOf(
                CloudSeam.Pass(plan[0], listOf(before, cutTail)),
                CloudSeam.Pass(plan[1], listOf(runUpRepeat, whole, repeatedHead, after)),
            )
        )
        assertEquals(listOf(before, whole, repeatedHead, after), joined)
        assertFalse("the cut tail survived", cutTail in joined)
        assertEquals("a line was repeated", joined.map { it.text }.distinct().size, joined.size)
        assertTrue("lines out of order", joined.zipWithNext().all { (a, b) -> a.startMs <= b.startMs })
    }

    @Test
    fun `exactly the measured segments give one copy of the seam words`() {
        val joined = CloudSeam.join(
            listOf(
                CloudSeam.Pass(plan[0], listOf(before, cutTail)),
                CloudSeam.Pass(plan[1], listOf(repeatedHead, after)),
            )
        )
        assertEquals(1, joined.count { it.text.contains("לוינטר") })
        assertNull(joined.firstOrNull { it.text.endsWith("לוינטר כ") })
    }

    @Test
    fun `a tail is kept when the next pass heard nothing`() {
        val joined = CloudSeam.join(listOf(CloudSeam.Pass(plan[0], listOf(before, cutTail)), CloudSeam.Pass(plan[1], emptyList())))
        assertEquals(listOf(before, cutTail), joined)
    }

    @Test
    fun `a segment ending well before the seam is not touched`() {
        val early = TranscriptSegment(280_000, 290_000, "earlier")
        val next = TranscriptSegment(300_500, 302_000, "next")
        val joined = CloudSeam.join(listOf(CloudSeam.Pass(plan[0], listOf(early)), CloudSeam.Pass(plan[1], listOf(next))))
        assertEquals(listOf(early, next), joined)
    }

    @Test
    fun `a single pass is returned as it came`() {
        val one = ChunkPlan.plan(60_000L)
        assertEquals(listOf(before), CloudSeam.join(listOf(CloudSeam.Pass(one[0], listOf(before)))))
    }

    // ── G10 §5.3: the shared pause (#319, L3) ───────────────────────────────────────────────
    // §11: "CloudSeamTest: the measured numbers; a shared-pause straddle (RED); no pause → byte-for-byte today; the
    // earliest partner (L3)."

    @Test
    fun `the measured numbers still join as before, and count one seam with no shared pause`() {
        val joined = CloudSeam.joinCounted(
            listOf(CloudSeam.Pass(plan[0], listOf(before, cutTail)), CloudSeam.Pass(plan[1], listOf(repeatedHead, after))),
        )
        assertEquals(listOf(before, repeatedHead, after), joined.segments)
        assertEquals(0, joined.agreed)
        assertEquals(1, joined.total)
    }

    @Test
    fun `a shared pause in the overlap is where the seam is cut, so a straddling line is neither dropped nor repeated`() {
        // Pass 1 split "b" and "c" at 296.0 s; pass 2 heard them as one line from 285.5 s. Both passes paused at 285 s.
        val a = TranscriptSegment(270_000, 285_000, "a")
        val b = TranscriptSegment(285_500, 296_000, "b")
        val cCut = TranscriptSegment(296_500, 300_000, "c-")
        val a2 = TranscriptSegment(270_100, 285_000, "a")
        val bc = TranscriptSegment(285_500, 301_000, "b c")
        val d = TranscriptSegment(301_500, 305_000, "d")
        val joined = CloudSeam.joinCounted(
            listOf(CloudSeam.Pass(plan[0], listOf(a, b, cCut)), CloudSeam.Pass(plan[1], listOf(a2, bc, d))),
        )
        // The earlier rule kept a, b and d: "c" was lost (bc's middle lies before b's end).
        assertEquals(listOf(a, bc, d), joined.segments)
        assertEquals(1, joined.agreed)
        assertEquals(1, joined.total)
    }

    @Test
    fun `of several partners the earliest start wins (L3), and the latest shared pause is taken`() {
        val early = TranscriptSegment(271_000, 280_000, "early")
        val late = TranscriptSegment(280_200, 290_000, "late")
        val tail = TranscriptSegment(290_100, 299_900, "tail-")
        val p1 = TranscriptSegment(270_500, 279_900, "early")
        val p2 = TranscriptSegment(289_600, 290_900, "partner one")
        val p3 = TranscriptSegment(291_000, 300_500, "partner two")
        val joined = CloudSeam.join(
            listOf(CloudSeam.Pass(plan[0], listOf(early, late, tail)), CloudSeam.Pass(plan[1], listOf(p1, p2, p3))),
        )
        // Candidates 280 000 (partner 279 900) and 290 000 (partners 289 600 and 291 000): the latest, cut at 289 600.
        assertEquals(listOf(early, late, p2, p3), joined)
    }

    @Test
    fun `segments a service returned out of order are taken in start order, ties in the service's order`() {
        val x = TranscriptSegment(301_000, 302_000, "x")
        val y = TranscriptSegment(301_000, 303_000, "y")
        val w = TranscriptSegment(300_500, 300_900, "w")
        val joined = CloudSeam.join(listOf(CloudSeam.Pass(plan[0], listOf(before)), CloudSeam.Pass(plan[1], listOf(x, y, w))))
        assertEquals(listOf(before, w, x, y), joined)
    }

    @Test
    fun `with no shared pause the result is byte for byte the earlier rule`() {
        val cases = listOf(
            listOf(listOf(before, cutTail), listOf(repeatedHead, after)),
            listOf(listOf(before, cutTail), emptyList()),
            listOf(listOf(TranscriptSegment(280_000, 290_000, "earlier")), listOf(TranscriptSegment(300_500, 302_000, "next"))),
            listOf(emptyList(), listOf(after)),
            listOf(listOf(before), listOf(TranscriptSegment(299_500, 299_800, "short"), after)),
        )
        for (case in cases) {
            val passes = case.mapIndexed { i, segments -> CloudSeam.Pass(plan[i], segments) }
            assertEquals(case.toString(), earlierRule(passes), CloudSeam.join(passes))
        }
    }

    /** The join as it was before G10-E, copied verbatim: the no-pause reference. */
    private fun earlierRule(passes: List<CloudSeam.Pass>): List<TranscriptSegment> {
        val result = mutableListOf<TranscriptSegment>()
        var previous: ChunkPlan.Chunk? = null
        for (pass in passes) {
            val prior = previous
            if (prior == null) {
                result += pass.segments
            } else if (pass.segments.isNotEmpty()) {
                while (result.isNotEmpty() && prior.endMs > 0 && result.last().endMs >= prior.endMs - CloudSeam.EDGE_MS) {
                    result.removeAt(result.lastIndex)
                }
                val cutoff = result.lastOrNull()?.endMs ?: Long.MIN_VALUE
                result += pass.segments.filter { (it.startMs + it.endMs) / 2 >= cutoff }
            }
            previous = pass.chunk
        }
        return result
    }
}
