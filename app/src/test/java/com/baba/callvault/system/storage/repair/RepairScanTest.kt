/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.repair.RepairScan.Check
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one-time scan for 2.5.1's cut-off files (G02-E2 brief, correction 2; hunt rows "the scan's source and its timeout stop" and
 * "the skipped merged and superseded originals"): catalog rows only, device-local only, bounded, and UNKNOWN is skipped and counted.
 */
class RepairScanTest {
    private val local = "content://com.android.externalstorage.documents/tree/primary%3ACallVault/document/primary%3ACallVault%2F"
    private fun row(name: String, uri: String? = local + name, duration: Long? = null, drive: String? = null) =
        RecordingEntry(name, localUri = uri, driveUri = drive, localSizeBytes = 100L, durationSeconds = duration, origin = RecordingOrigin.RECORDED)

    private fun scan(
        rows: List<RecordingEntry>, merged: Set<String> = emptySet(), superseded: Set<String> = emptySet(), queued: Set<String> = emptySet(),
        clock: () -> Long = { 0L }, check: (RecordingEntry) -> Check = { Check.CUT_OFF },
    ): Pair<RepairScan.Report, List<String>> {
        val opened = ArrayList<String>()
        val r = RepairScan.run(rows, merged, superseded, queued, clock) { opened += it.displayName; check(it) }
        return r to opened
    }

    @Test
    fun `only m4a rows with no remembered length on a device-local document are opened`() {
        val (r, opened) = scan(
            listOf(
                row("a.m4a"),
                row("b.m4a", duration = 30L),
                row("c.ogg"),
                row("d.m4a", uri = null, drive = "content://com.google.android.apps.docs.storage/document/x"),
                row("e.m4a", uri = "content://com.google.android.apps.docs.storage/tree/x/document/e"),
                row("f.m4a", uri = "file:///sdcard/CallVault/f.m4a"),
            ),
        )
        assertEquals(listOf("a.m4a", "f.m4a"), opened)
        assertEquals(2, r.skippedCloud)
        assertEquals(listOf("a.m4a", "f.m4a"), r.broken.map { it.displayName })
        assertTrue(r.complete)
        assertEquals("scan: checked=2 broken=2 skipped_cloud=2 skipped_unknown=0 stopped=none", r.line().render())
    }

    @Test
    fun `merged, superseded, already queued and our own saved raws are never opened or queued`() {
        val (r, opened) = scan(
            listOf(row("m.m4a"), row("p.m4a"), row("s.m4a"), row("q.m4a"), row("x (not playable).m4a"), row("y (repaired).m4a"), row("z.m4a")),
            merged = setOf("m.m4a", "p.m4a"), superseded = setOf("s.m4a"), queued = setOf("q.m4a"),
        )
        assertEquals(listOf("z.m4a"), opened)
        assertEquals(listOf("z.m4a"), r.broken.map { it.displayName })
    }

    @Test
    fun `a file that plays is not queued, and an unreadable one is skipped and counted as UNKNOWN`() {
        val (r, _) = scan(listOf(row("a.m4a"), row("b.m4a")), check = { if (it.displayName == "a.m4a") Check.FINE else Check.UNKNOWN })
        assertTrue(r.broken.isEmpty())
        assertEquals(1, r.skippedUnknown)
        assertFalse("an UNKNOWN row leaves the scan incomplete, so it runs again", r.complete)
    }

    @Test
    fun `the run stops after three open timeouts, never opening a fourth`() {
        val rows = (1..10).map { row("t$it.m4a") }
        val (r, opened) = scan(rows, check = { Check.TIMED_OUT })
        assertEquals(3, opened.size)
        assertEquals("timeouts", r.stoppedBy)
        assertEquals(3, r.skippedUnknown)
        assertFalse(r.complete)
    }

    @Test
    fun `the run stops at 60 s in total`() {
        var now = 0L
        val rows = (1..10).map { row("t$it.m4a") }
        val (r, opened) = scan(rows, clock = { now }, check = { now += 25_000L; Check.FINE })
        assertEquals(3, opened.size)
        assertEquals("time", r.stoppedBy)
    }

    @Test
    fun `the run stops at 500 files`() {
        val rows = (1..600).map { row("t$it.m4a") }
        val (r, opened) = scan(rows, check = { Check.FINE })
        assertEquals(500, opened.size)
        assertEquals("files", r.stoppedBy)
        assertFalse(r.complete)
    }

    @Test
    fun `local means the external-storage provider or a plain file, nothing else`() {
        assertTrue(RepairScan.isLocal(local + "a.m4a"))
        assertTrue(RepairScan.isLocal("file:///sdcard/a.m4a"))
        assertFalse(RepairScan.isLocal("content://com.google.android.apps.docs.storage/document/a"))
        assertFalse(RepairScan.isLocal("content://com.android.externalstorage.documents.evil/document/a"))
        assertFalse(RepairScan.isLocal(null))
        assertFalse(RepairScan.isLocal("not a uri"))
    }

    // ---- round 2, Kotlin LOW 2: a persisted cursor, so more than one run's worth of rows still completes

    @Test
    fun `twelve hundred eligible rows complete over three runs, each starting where the last stopped`() {
        val rows = (1..1200).map { row("t%04d.m4a".format(it)) }
        var state: com.baba.callvault.data.recordings.db.RepairScanStateEntry? = null
        val opened = ArrayList<String>()
        repeat(3) {
            val r = RepairScan.run(rows, emptySet(), emptySet(), emptySet(), { 0L }, startAfter = state?.cursor) { opened += it.displayName; Check.FINE }
            state = RepairScan.nextState(state, r, unqueued = emptyList(), nowMs = 9L)
        }
        assertEquals("every row once", 1200, opened.toSet().size)
        assertEquals(1200, opened.size)
        assertEquals(9L, state!!.completedAt)
    }

    @Test
    fun `an UNKNOWN anywhere in the pass means a new pass at the end, never done`() {
        val rows = (1..600).map { row("t%04d.m4a".format(it)) }
        var state: com.baba.callvault.data.recordings.db.RepairScanStateEntry? = null
        val r1 = RepairScan.run(rows, emptySet(), emptySet(), emptySet(), { 0L }) { if (it.displayName == "t0007.m4a") Check.UNKNOWN else Check.FINE }
        state = RepairScan.nextState(state, r1, emptyList(), 9L)
        assertEquals("t0500.m4a", state.cursor)
        assertTrue(state.passHadUnknown)
        val r2 = RepairScan.run(rows, emptySet(), emptySet(), emptySet(), { 0L }, startAfter = state.cursor) { Check.FINE }
        state = RepairScan.nextState(state, r2, emptyList(), 9L)
        assertEquals(null, state.completedAt)
        assertEquals("the next start begins a new pass", null, state.cursor)
        assertFalse(state.passHadUnknown)
    }

    // ---- round 2 follow-up, E2r2-1: a pass with an unreadable file starts over at most 3 times, then completes

    @Test
    fun `a file that is never readable restarts the pass three times at most, then the scan completes with it recorded as skipped`() {
        val stuck = "t0002.m4a"
        val rows = (1..5).map { row("t%04d.m4a".format(it)) } + row("q.m4a", uri = null) // a row with no local copy, never opened
        var state: com.baba.callvault.data.recordings.db.RepairScanStateEntry? = null
        var passes = 0
        while (state?.completedAt == null) {
            check(++passes <= 10) { "the scan never completes" }
            val r = RepairScan.run(rows, emptySet(), emptySet(), emptySet(), { 0L }, startAfter = state?.cursor) {
                if (it.displayName == stuck) Check.TIMED_OUT else Check.FINE
            }
            state = RepairScan.nextState(state, r, emptyList(), 9L)
        }
        assertEquals("one first pass and three restarts", 4, passes)
        assertEquals(RepairScan.MAX_RESTARTS, state!!.restarts)
        assertEquals("timeout\t$stuck", state!!.skipped)
        val line = RepairScan.skippedLine(state!!)!!.render()
        assertTrue(line, line.contains("timeout=1"))
        assertFalse("the always-on line never names the file: $line", line.contains("t0002"))
    }

    @Test
    fun `a clean pass after a restart completes with nothing skipped and no skipped line`() {
        val rows = listOf(row("a.m4a"), row("b.m4a"))
        var reads = 0
        val r1 = RepairScan.run(rows, emptySet(), emptySet(), emptySet(), { 0L }) { if (it.displayName == "a.m4a" && reads++ == 0) Check.UNKNOWN else Check.FINE }
        val s1 = RepairScan.nextState(null, r1, emptyList(), 9L)
        assertEquals(1, s1.restarts)
        val r2 = RepairScan.run(rows, emptySet(), emptySet(), emptySet(), { 0L }, startAfter = s1.cursor) { Check.FINE }
        val s2 = RepairScan.nextState(s1, r2, emptyList(), 9L)
        assertEquals(9L, s2.completedAt)
        assertEquals("", s2.skipped)
        assertEquals(null, RepairScan.skippedLine(s2))
    }

    @Test
    fun `a found file that could not be queued counts as unreadable for the cap`() {
        val rows = listOf(row("a.m4a"))
        var state: com.baba.callvault.data.recordings.db.RepairScanStateEntry? = null
        repeat(4) {
            val r = RepairScan.run(rows, emptySet(), emptySet(), emptySet(), { 0L }, startAfter = state?.cursor) { Check.CUT_OFF }
            state = RepairScan.nextState(state, r, listOf(RepairScan.REASON_NOT_QUEUED to "a.m4a"), 9L)
        }
        assertEquals(9L, state!!.completedAt)
        assertTrue(RepairScan.skippedLine(state!!)!!.render().contains("not_queued=1"))
    }
}
