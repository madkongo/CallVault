/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.health.CapturedGap
import com.baba.callvault.server.CaptureRecoveryLog
import com.baba.callvault.server.DirectGapsLine
import com.baba.callvault.server.GapFill
import com.baba.callvault.server.GapStats
import com.baba.callvault.server.ReadFaultFacts
import com.baba.callvault.server.ReadFaultTally
import com.baba.callvault.server.ReadGapStats
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #569, #571: the recorder's two new capture-health pieces, and what the app does with them at the end of a carrier call. */
class DirectGapsAppTest {

    private val line = DirectGapsLine.build(
        ReadGapStats(reopens = 1, probes = 2, deadFrames = 72_000L, unrecoveredMs = 0L, incidentsNotKeyed = 1),
        GapStats(filledUnseenFrames = 96_000L, filledDroppedFrames = 1_024L, zeroPiecesDropped = 3L, splicedFrames = 480L, spans = listOf(GapFill.Span(30_000L, 1_500L), GapFill.Span(61_000L, 20L))),
        queueDropFrames = 24_000L,
    )!!

    @Test
    fun `the line the recorder writes is read back with every number`() {
        val g = RecorderHealthText.directGaps("readErrors=5\n$line\nfinish: id=1")!!
        assertEquals(1, g.reopens); assertEquals(2, g.probes)
        assertEquals(1_500L, g.deadMs)
        assertEquals((96_000L + 1_024L) * 1000 / 48_000, g.filledMs)
        assertEquals(500L + 21L, g.dropFilledMs)
        assertEquals(3L, g.zeroDropped)
        assertEquals(10L, g.splicedMs)
        assertEquals(1, g.incidentsNotKeyed)
        assertEquals(listOf(CapturedGap(30_000L, 1_500L), CapturedGap(61_000L, 20L)), g.spans)
    }

    @Test
    fun `a clean capture writes no direct gaps line at all`() {
        assertNull(DirectGapsLine.build(null, null, 0L))
        assertNull(DirectGapsLine.build(ReadGapStats(0, 0, 0L, 0L, 0), GapStats.NONE, 0L))
    }

    @Test
    fun `a line without spans says a dash and parses to none`() {
        val l = DirectGapsLine.build(ReadGapStats(0, 0, 0L, 5_000L, 0), GapStats.NONE, 0L)!!
        assertTrue(l, l.endsWith("spans=-"))
        assertEquals(emptyList<CapturedGap>(), RecorderHealthText.directGaps(l)!!.spans)
        assertEquals(5_000L, RecorderHealthText.directGaps(l)!!.unrecoveredMs)
    }

    @Test
    fun `at most eight spans are written`() {
        val l = DirectGapsLine.build(ReadGapStats(0, 0, 1L, 0L, 0), GapStats(1L, 0L, 0L, 0L, List(12) { GapFill.Span(it * 1_000L, 10L) }), 0L)!!
        assertEquals(8, RecorderHealthText.directGaps(l)!!.spans.size)
    }

    @Test
    fun `the recovery summary after the marker is never read as this call's line`() {
        val text = "readErrors=5" + CaptureRecoveryLog.MARKER + line
        assertNull(RecorderHealthText.directGaps(text))
        assertNull(RecorderHealthText.directGaps(null))
        assertNull(RecorderHealthText.directGaps("direct gaps: reopens=x"))
    }

    @Test
    fun `an adversarial long line is refused in bounded time`() {
        val hostile = "direct gaps: reopens=1 probes=1 deadMs=1 filledMs=1 dropFilledMs=1 zeroDropped=1 splicedMs=1 unrecoveredMs=1 incidentsNotKeyed=1 spans=" + "1+1,".repeat(50_000)
        val t0 = System.nanoTime()
        assertNull(RecorderHealthText.directGaps(hostile))
        assertTrue("took ${(System.nanoTime() - t0) / 1_000_000} ms", (System.nanoTime() - t0) < 500_000_000L)
        val digits = "direct gaps: reopens=" + "9".repeat(100_000)
        assertNull(RecorderHealthText.directGaps(digits))
    }

    @Test
    fun `the read-fault line keeps matching with and without the recovered time`() {
        val old = "readErrors=3 firstCode=-6(DEAD_OBJECT) longestRun=3 longestRunMs=70"
        val withRecovered = ReadFaultTally().apply { onRead(-6, 0L); noteNoAudio(1_900L); closeRunRecovered(1_900L) }.summary()!!
        assertTrue(withRecovered, withRecovered.contains("recoveredMs=1900"))
        for (l in listOf(old, "$old emptyReads=4", "$old emptyReads=4 recoveredMs=900", "$old recoveredMs=900", withRecovered)) {
            assertTrue(l, RecorderHealthText.readFaults(l) != null)
            assertEquals("the recovered time is accepted and not shown: $l", l.removeSuffix(" unreturnedMs=0").replace(Regex(" recoveredMs=\\d+"), ""), RecorderHealthText.healthLine(l)!!.let { SafeLine.of(VoipLines.CO_NORMAL_CAPTURE_HEALTH, it).render() }.removePrefix("normal-mode app call capture health: "))
        }
        assertEquals(70L, ReadFaultFacts.of("$old recoveredMs=900").longestRunMs)
    }

    @Test
    fun `at the call end one line is written and the spans go to the details file, unless the composite published its gaps`() {
        val logged = ArrayList<String>()
        val published = ArrayList<List<CapturedGap>>()

        assertTrue(DirectGapsCallEnd.apply(line, compositePublishedGaps = false, log = { logged += it.render() }, publishGaps = { published += it }))
        assertEquals(1, logged.size)
        assertTrue(logged[0], logged[0] == "direct capture gaps: reopens=1 probes=2 deadMs=1500 filledMs=2021 splicedMs=10 unrecoveredMs=0")
        assertEquals(listOf(listOf(CapturedGap(30_000L, 1_500L), CapturedGap(61_000L, 20L))), published)

        logged.clear(); published.clear()
        assertTrue(DirectGapsCallEnd.apply(line, compositePublishedGaps = true, log = { logged += it.render() }, publishGaps = { published += it }))
        assertEquals("the line is still written", 1, logged.size)
        assertEquals("one publisher per session", emptyList<List<CapturedGap>>(), published)
    }

    @Test
    fun `a clean call writes nothing at the call end`() {
        val logged = ArrayList<String>()
        assertFalse(DirectGapsCallEnd.apply("readErrors=0", false, { logged += it.render() }, { error("no gaps to publish") }))
        assertFalse(DirectGapsCallEnd.apply(null, false, { logged += it.render() }, { error("no gaps to publish") }))
        assertTrue(logged.isEmpty())
    }
}
