/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.os.Bundle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G16 §5.3 (#344), `WorkerGapLogTest` of §7: the classes, the cap, the freeze flag and its TTL, with fake clocks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkerGapLogTest {

    private val lines = ArrayList<String>()
    private var e = 1_000_000L
    private var u = 500_000L
    private var w = 1_800_000_000_000L
    private val store = object : WorkerGapLog.FreezeStore {
        val marks = HashMap<String, Long>()
        override fun seenAt(worker: String) = marks[worker]
        override fun mark(worker: String, at: Long) { marks[worker] = at }
    }
    private val gap = WorkerGapLog.typed("retention", { lines += it.render() }, store, elapsed = { e }, uptime = { u }, wall = { w })

    /** Advances the clocks by [gapMs], of which [awakeMs] awake, with [providerMs] of it inside one provider call. */
    private fun pass(gapMs: Long, awakeMs: Long, providerMs: Long = 0L) {
        gap.timed { e += providerMs; u += minOf(providerMs, awakeMs) }
        e += gapMs - providerMs
        u += awakeMs - minOf(providerMs, awakeMs)
        w += gapMs
    }

    @Test
    fun `a gap over 60 s is one line with its class, and 60 s or less writes nothing`() {
        gap.tick("age")
        pass(60_000L, 60_000L)
        gap.tick("age")
        assertTrue(lines.toString(), lines.isEmpty())
        pass(100_000L, 90_000L)
        gap.tick("age")
        assertEquals(
            listOf("bg gap: worker=retention phase=age gap_ms=100000 awake_ms=90000 in_call_ms=0 class=awake approx=yes"),
            lines,
        )
    }

    @Test
    fun `awake is at least 0_8 of the gap, asleep under 0_2, mixed between`() {
        assertEquals("awake", WorkerGapLog.classOf(100_000L, 80_000L))
        assertEquals("mixed", WorkerGapLog.classOf(100_000L, 79_999L))
        assertEquals("mixed", WorkerGapLog.classOf(100_000L, 20_000L))
        assertEquals("asleep", WorkerGapLog.classOf(100_000L, 19_999L))
    }

    @Test
    fun `every gap is its own event, at most five lines, then one summary`() {
        gap.tick("cap")
        repeat(7) { pass(70_000L, 0L); gap.tick("cap") }
        gap.finish()
        assertEquals(6, lines.size)
        assertTrue(lines.take(5).all { it.startsWith("bg gap: worker=retention phase=cap gap_ms=70000") && it.contains("class=asleep") })
        assertEquals("bg gap: worker=retention summary gaps=7 logged=5 held_back=2 longest_ms=70000", lines.last())
    }

    @Test
    fun `a run with no held-back line writes no summary`() {
        gap.tick("age")
        pass(70_000L, 70_000L)
        gap.tick("age")
        gap.finish()
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("phase=age"))
    }

    @Test
    fun `work between two passes is never judged a gap (round 2, M2)`() {
        gap.tick("age")
        pass(200_000L, 200_000L) // the cap pass's set-up: content keys over every entry, untimed
        gap.tick("cap")
        pass(200_000L, 200_000L)
        gap.tick("untracked_device")
        assertTrue(lines.toString(), lines.isEmpty())
        assertNull(store.marks["retention"])
    }

    @Test
    fun `the run's end is never judged a gap (round 2, M2)`() {
        gap.tick("age")
        pass(300_000L, 300_000L) // the orphaned-sidecar clean-up after the last pass
        gap.finish()
        assertTrue(lines.toString(), lines.isEmpty())
        assertNull(store.marks["retention"])
    }

    @Test
    fun `a big first run with slow internal work inside a pass sets no freeze_seen (round 2, M2)`() {
        gap.tick("age")
        repeat(3) {
            pass(150_000L, 150_000L, providerMs = 140_000L) // a content-key read for isKept, timed
            gap.tick("age")
        }
        gap.finish()
        assertNull(store.marks["retention"])
        assertTrue(lines.all { it.contains("in_call_ms=140000") })
    }

    @Test
    fun `retention times its slow internal reads, and the sweep its own provider calls`() {
        val r = "system/storage/RetentionSweepWorker.kt"
        assertTrue(G16dSource.body(r, "for (entry in catalogue)").contains("gap.timed { isKept(keepDevice"))
        assertTrue(G16dSource.body(r, "for (entry in catalogue)").contains("gap.timed { isKept(keepDrive"))
        // #690 D24: the cap asks the device keep through isKept (which counts why it kept the copy); still timed.
        assertTrue(G16dSource.body(r, "private suspend fun sweepStorageCap(").contains("gap.timed { isKept(keepDevice, entry, entry.localUri"))
        val text = G16dSource.text(r)
        assertEquals("the untracked deletion pass is gone (#157), so no keyOfItem read", 0, Regex("""keyOfItem""").findAll(text).count())
        assertTrue(text.contains("gap.timed { RecordingSidecars.deleteOrphanedFor("))
        val copy = G16dSource.body("system/storage/SyncSweepWorker.kt", "for (entry in DriveSweepOrder.newestFirst(pending))")
        assertTrue(copy.contains("SafHelper.deleteDocument(") && copy.contains("gap.timed { SafHelper.deleteDocument(live") && copy.contains("gap.timed { live.length() }"))
        assertTrue(copy.contains("gap.timed { documentOf(fileUri)?.type }"))
    }

    @Test
    fun `an awake gap of 120 s with little provider time sets freeze_seen, a long provider call does not`() {
        gap.tick("age")
        pass(130_000L, 130_000L, providerMs = 100_000L)
        gap.tick("age")
        assertNull("the gap was mostly a provider call", store.marks["retention"])
        assertTrue(lines.last().contains("in_call_ms=100000"))

        pass(130_000L, 130_000L, providerMs = 10_000L)
        gap.tick("age")
        assertEquals(w, store.marks["retention"])

        val first = w
        pass(125_000L, 125_000L)
        gap.tick("age")
        assertEquals("refreshed by each new gap", first + 125_000L, store.marks["retention"])
    }

    @Test
    fun `an asleep, a mixed or a short awake gap never sets freeze_seen`() {
        gap.tick("age")
        pass(300_000L, 1_000L); gap.tick("age")
        pass(300_000L, 150_000L); gap.tick("age")
        pass(110_000L, 110_000L); gap.tick("age")
        assertNull(store.marks["retention"])
    }

    @Test
    fun `freeze_seen counts for 30 days, and a stamp far in the future does not`() {
        val day = 24 * 60 * 60_000L
        assertTrue(WorkerGapLog.freezeRecent(w - 29 * day, w))
        assertFalse(WorkerGapLog.freezeRecent(w - 31 * day, w))
        assertFalse(WorkerGapLog.freezeRecent(null, w))
        assertTrue("a small clock step back still counts", WorkerGapLog.freezeRecent(w + 60_000L, w))
        assertFalse("a stamp days ahead (a clock moved back) is not trusted", WorkerGapLog.freezeRecent(w + 3 * day, w))
    }

    @Test
    fun `a throwing sink or store never escapes a tick`() {
        val bad = WorkerGapLog.typed(
            "sync", { error("disk full") },
            object : WorkerGapLog.FreezeStore {
                override fun seenAt(worker: String): Long? = error("prefs")
                override fun mark(worker: String, at: Long) = error("prefs")
            },
            elapsed = { e }, uptime = { u }, wall = { w },
        )
        bad.tick("copy")
        e += 200_000L; u += 200_000L
        bad.tick("copy")
        bad.finish()
    }

    @Test
    fun `the timed copier passes every outcome through and counts its time`() = runBlocking<Unit> {
        val reply = DriveCopyClient.Outcome.TimedOut
        val inner = object : DriveCopier {
            override val where = "x"
            override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome { e += 90_000L; return reply }
            override fun close() = Unit
        }
        gap.tick("copy")
        assertEquals(reply, TimedCopier(inner, gap).call(1, Bundle(), 1L))
        e += 40_000L; u += 130_000L
        gap.tick("copy")
        assertTrue(lines.single(), lines.single().contains("in_call_ms=90000"))
    }

    @Test
    fun `the workers tick once per item in every pass and the sweep hands the tick to the proofs`() {
        val retention = G16dSource.text("system/storage/RetentionSweepWorker.kt")
        assertTrue(G16dSource.body("system/storage/RetentionSweepWorker.kt", "for (entry in catalogue)").contains("gap.tick(\"age\")"))
        assertTrue(G16dSource.body("system/storage/RetentionSweepWorker.kt", "for (name in doomed)").contains("gap.tick(\"cap\")"))
        assertTrue(retention.contains("gap.finish()"))
        val sync = G16dSource.text("system/storage/SyncSweepWorker.kt")
        assertTrue(G16dSource.body("system/storage/SyncSweepWorker.kt", "for (entry in DriveSweepOrder.newestFirst(pending))").contains("gap.tick(\"copy\")"))
        assertTrue(sync.contains("tick = gap::tick"))
        assertTrue(sync.contains("TimedCopier("))
        assertTrue(G16dSource.body("system/storage/MoveProof.kt", ".take(MAX_MOVE_PROOFS_PER_RUN))").contains("runCatchingSuspend { tick(\"proof\") }"))
    }
}
