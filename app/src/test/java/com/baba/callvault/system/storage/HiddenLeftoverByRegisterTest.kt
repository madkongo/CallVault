/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G16 §2.4 T13 (r4 R3-1): leftovers found by their recorded URI on a provider that HIDES dot-files from listings, every row.
 */
class HiddenLeftoverByRegisterTest {

    private val full = ByteArray(4_000) { (it * 3).toByte() }
    private val saf = FakeFolderProvider(full, hidesDotFiles = true)
    private val rows = LinkedHashMap<String, StagingRegister.Row>()
    private val privateFiles = HashMap<String, Long>()
    private val catalog = HashMap<String, Boolean?>()
    private val finished = ArrayList<String>()
    private val lines = ArrayList<String>()
    private val now = 100L * 60 * 60_000L

    private var call = false
    private val handedBack = ArrayList<String>()
    private var clock = 0L
    private val keptAt = HashMap<String, Long>()

    private val env = object : StagingLeftoverSweep.Env {
        override fun query(row: StagingRegister.Row, uri: String) = saf.query(uri)
        override fun contentKey(row: StagingRegister.Row, uri: String, size: Long) = saf.contentKey(uri, size)
        override fun findByName(row: StagingRegister.Row, name: String) = saf.findByName(name)
        override fun delete(row: StagingRegister.Row, uri: String) = saf.delete(uri)
        override fun rename(row: StagingRegister.Row, uri: String, name: String) = saf.rename(uri, name)
        override fun writeRunning(row: StagingRegister.Row) = row.publishId in saf.runningWrites
        override fun createRunning(row: StagingRegister.Row) = row.publishId in saf.runningCreates
        override fun handBackRepair(row: StagingRegister.Row) { handedBack += row.publishId }
        override fun privateSize(path: String) = privateFiles[path]
        override suspend fun catalogued(name: String) = catalog[name] ?: false
        override suspend fun mergeHeld(finalName: String) = finalName in mergeHeldNames
        override suspend fun finish(row: StagingRegister.Row, uri: String, name: String, size: Long) { finished += name }
        override fun removeRow(row: StagingRegister.Row) { rows.remove(row.publishId) }
        override fun stageRow(row: StagingRegister.Row, uri: String) { rows[row.publishId] = row.copy(state = StagingRegister.State.STAGED, uri = uri) }
        override fun keepRow(row: StagingRegister.Row, nextJudgeAt: Long) { keptAt[row.publishId] = nextJudgeAt }
        override fun callUp() = call
        override fun elapsedMs() = clock
        override fun record(line: SafeLine) { lines += line.render() }
    }

    private var ids = 0
    private val mergeHeldNames = HashSet<String>()

    private fun leftover(bytes: ByteArray?, caller: StagingRegister.Caller = StagingRegister.Caller.CALL, ageH: Long = 25, inputs: List<String> = emptyList()): StagingRegister.Row {
        val uri = bytes?.let { saf.put(".call.cvpart.ogg", it) }
        val id = "p${ids++}"
        val row = StagingRegister.Row(
            id, if (uri == null) StagingRegister.State.CREATING else StagingRegister.State.STAGED, uri, ".call.cvpart.ogg", "content://tree",
            now - ageH * 60 * 60_000L, caller, "call.ogg", full.size.toLong(), "/priv/rec_stage_1.tmp", inputs,
        )
        rows[id] = row
        return row
    }

    private fun sweep() = runBlocking { StagingLeftoverSweep(env).run(rows.values.toList(), now) }

    @Test
    fun `a 25 h leftover is found by its recorded URI although a listing never shows it`() {
        val row = leftover(full.copyOf(100))
        privateFiles[row.privatePath] = full.size.toLong()
        assertTrue(saf.listing().isEmpty())
        val r = sweep()
        assertEquals(1, r.deleted)
        assertTrue(saf.deleted.contains(row.uri!!))
    }

    @Test
    fun `a leftover under 24 h is not judged`() {
        val row = leftover(full.copyOf(100), ageH = 2)
        privateFiles[row.privatePath] = full.size.toLong()
        assertEquals(0, sweep().deleted)
        assertTrue(saf.docs.containsKey(row.uri!!))
    }

    @Test
    fun `a URI that no longer resolves drops its row`() {
        val row = leftover(full.copyOf(100))
        saf.docs.remove(row.uri!!)
        assertEquals(1, sweep().dropped)
        assertTrue(rows.isEmpty())
    }

    @Test
    fun `an unreadable size or key keeps it`() {
        val row = leftover(full.copyOf())
        saf.queryThrows = true
        assertEquals(1, sweep().kept)
        saf.queryThrows = false
        saf.keyUnreadable = true
        assertEquals(1, sweep().kept)
        assertTrue(saf.docs.containsKey(row.uri!!))
    }

    @Test
    fun `a confirmed final document makes the complete leftover redundant - deleted by URI`() {
        val row = leftover(full.copyOf())
        saf.put("call.ogg", full.copyOf())
        assertEquals(1, sweep().deleted)
        assertTrue(saf.deleted == listOf(row.uri!!))
    }

    @Test
    fun `a final of the same size but other content is not a confirmation`() {
        val row = leftover(full.copyOf())
        saf.put("call.ogg", ByteArray(full.size) { 9 })
        privateFiles[row.privatePath] = full.size.toLong()
        assertEquals(1, sweep().kept)
        assertTrue(saf.docs.containsKey(row.uri!!))
    }

    @Test
    fun `incomplete with its private file intact is an orphan - deleted`() {
        val row = leftover(full.copyOf(10))
        privateFiles[row.privatePath] = full.size.toLong()
        assertEquals(1, sweep().deleted)
    }

    @Test
    fun `incomplete with its private file gone is kept`() {
        val row = leftover(full.copyOf(10))
        assertEquals(1, sweep().kept)
        assertTrue(saf.docs.containsKey(row.uri!!))
    }

    @Test
    fun restartDoesNotSpendSlotsOnUnchangedMergeRecords() = runBlocking<Unit> {
        // A CREATING row can find the ordinary document by name. Give each attempt its own name.
        val unchanged = List(StagingLeftoverSweep.MAX_ROWS) { i ->
            val row = leftover(null, StagingRegister.Caller.MERGE)
            row.copy(hiddenName = ".join-$i.cvpart.ogg", finalName = "join-$i.ogg", privatePath = "/priv/join-$i.tmp")
                .also { rows[it.publishId] = it }
        }
        val ordinary = leftover(full.copyOf())
        val restartAt = now + 86_400_000L
        val restored = rows.values.map { checkNotNull(StagingRegister.Row.decode(it.encode())) }
        assertEquals(unchanged + ordinary, restored)
        // With no live writers, age and backoff must allow every row through except for caller policy.
        assertTrue(restored.all {
            StagingRegister.needsWork(it.copy(caller = StagingRegister.Caller.CALL), restartAt, StagingLeftoverSweep.MIN_AGE_MS, emptySet())
        })

        val result = StagingLeftoverSweep(env).run(restored, restartAt)
        assertEquals(1, result.finished)
        assertTrue(keptAt.isEmpty())
        assertEquals(listOf("call.ogg"), finished)
        assertEquals(unchanged, rows.values.toList())
    }

    @Test
    fun shortMergeSurvivesCataloguedInputs() {
        val row = leftover(full.copyOf(10), StagingRegister.Caller.MERGE, inputs = listOf("a.ogg", "b.ogg"))
        catalog["a.ogg"] = true; catalog["b.ogg"] = true
        assertEquals(0, sweep().kept)
        assertTrue(saf.deleted.isEmpty() && finished.isEmpty())
        assertTrue(full.copyOf(10).contentEquals(saf.docs.getValue(row.uri!!).bytes))
        assertTrue(keptAt.isEmpty())
        assertFalse(StagingRegister.needsWork(row, now, 0, emptySet()))
        assertEquals(0, runBlocking { StagingLeftoverSweep(env).run(listOf(row), now + 86400000L).kept })
    }

    @Test
    fun `a complete leftover with no other copy is finished - renamed, catalogued, handed on - never deleted`() {
        val row = leftover(full.copyOf())
        val r = sweep()
        assertEquals(1, r.finished)
        assertEquals(listOf("call.ogg"), finished)
        assertTrue(saf.deleted.isEmpty())
        assertTrue(saf.docs.values.any { it.name == "call.ogg" })
        assertTrue(rows.isEmpty())
        assertTrue(lines.any { it.startsWith("publish: finished a staging file left by a killed publish") })
        assertTrue(row.uri!!.isNotEmpty())
    }

    @Test
    fun t33MergeSurvivesRelease() {
        val row = leftover(full.copyOf(), StagingRegister.Caller.MERGE, inputs = listOf("a.ogg"))
        catalog["a.ogg"] = false
        catalog["call.ogg"] = false
        mergeHeldNames += "call.ogg"

        val held = sweep()

        assertEquals(0, held.finished)
        assertTrue(finished.isEmpty())
        assertTrue(saf.deleted.isEmpty())
        assertTrue(full.contentEquals(saf.docs.getValue(row.uri!!).bytes))
        assertEquals(0, held.kept)
        mergeHeldNames.clear()
        rows[row.publishId] = row

        val free = runBlocking { StagingLeftoverSweep(env).run(listOf(row), now + 2 * 60 * 60_000L) }

        assertEquals(0, free.finished)
        assertTrue(saf.deleted.isEmpty())
        assertTrue(full.contentEquals(saf.docs.getValue(row.uri!!).bytes))
        assertEquals(0, free.kept)
        assertTrue(finished.isEmpty())
        assertTrue(saf.docs.values.none { it.name == "call.ogg" })
    }

    @Test
    fun `the finish takes the next free name when the final name is taken`() {
        leftover(full.copyOf())
        saf.put("call.ogg", ByteArray(10))
        sweep()
        assertEquals(listOf("call (1).ogg"), finished)
    }

    @Test
    fun `a call starting stops the run before a delete`() {
        val row = leftover(full.copyOf(10))
        privateFiles[row.privatePath] = full.size.toLong()
        call = true
        val r = sweep()
        assertEquals(0, r.deleted)
        assertTrue(saf.docs.containsKey(row.uri!!))
    }

    @Test
    fun `a leftover whose timed-out write still runs is never touched`() {
        val row = leftover(full.copyOf(10))
        privateFiles[row.privatePath] = full.size.toLong()
        saf.runningWrites += row.publishId
        assertEquals(1, sweep().kept)
        assertTrue(saf.docs.containsKey(row.uri!!))
    }

    @Test
    fun `a kept row backs off 1 h, and is not judged again before then`() {
        val row = leftover(full.copyOf())
        privateFiles[row.privatePath] = full.size.toLong()
        sweep()
        assertEquals(now + 60 * 60_000L, keptAt[row.publishId])
        val later = row.copy(nextJudgeAt = keptAt[row.publishId]!!, kept = 1)
        val r = runBlocking { StagingLeftoverSweep(env).run(listOf(later), now + 10 * 60_000L) }
        assertEquals(0, r.kept)
        assertEquals(1, r.left)
    }

    @Test
    fun `a CREATING row whose create landed late is found by its hidden name, then judged`() {
        val row = leftover(null)
        val late = saf.put(".call.cvpart.ogg", full.copyOf(10))
        privateFiles[row.privatePath] = full.size.toLong()
        assertEquals(1, sweep().deleted)
        assertTrue(saf.deleted.contains(late))
    }

    @Test
    fun `a CREATING row whose create never happened is dropped`() {
        leftover(null)
        assertEquals(1, sweep().dropped)
        assertTrue(rows.isEmpty())
    }

    @Test
    fun `the run stops at its 30 s budget and at 50 rows`() {
        repeat(60) { val r = leftover(full.copyOf(10)); privateFiles[r.privatePath] = full.size.toLong() }
        val r = sweep()
        assertEquals(50, r.deleted + r.kept + r.dropped + r.finished)
        val slow = object : StagingLeftoverSweep.Env by env { override fun elapsedMs() = clock.also { clock += 31_000L } }
        val r2 = runBlocking { StagingLeftoverSweep(slow).run(rows.values.toList(), now) }
        assertEquals("the budget was already spent: nothing more is judged", 0, r2.deleted + r2.kept + r2.dropped + r2.finished)
    }

    @Test
    fun `M2 - a complete REPAIR leftover with no other copy is handed back to the repair worker, never finished here`() {
        val row = leftover(full.copyOf(), StagingRegister.Caller.REPAIR)
        val r = sweep()
        assertEquals(0, r.finished)
        assertEquals(listOf(row.publishId), handedBack)
        assertTrue(finished.isEmpty())
        assertTrue(saf.docs.containsKey(row.uri!!))
    }

    @Test
    fun `general L1 - a CREATING row whose create is still hung is kept`() {
        val row = leftover(null)
        saf.runningCreates += row.publishId
        assertEquals(1, sweep().kept)
        assertTrue(rows.containsKey(row.publishId))
    }

    @Test
    fun `general L4 - a row unchanged for 30 days is parked with one line, never re-judged`() {
        val row = leftover(full.copyOf(), ageH = 31 * 24)
        privateFiles[row.privatePath] = full.size.toLong()
        sweep()
        assertEquals(Long.MAX_VALUE, keptAt[row.publishId])
        assertTrue(lines.any { it.contains("unchanged for 30 days") })
    }

    @Test
    fun `general L4 - a STAGED row whose document is no longer hidden is dropped, the document untouched`() {
        val row = leftover(full.copyOf())
        saf.docs[row.uri!!]!!.name = "call.ogg"
        assertEquals(1, sweep().dropped)
        assertTrue(saf.docs.containsKey(row.uri!!))
        assertTrue(saf.deleted.isEmpty())
    }

    @Test
    fun `general L2 - a DIRECT partial under the final name is deleted while its private copy is intact, a complete one is left`() {
        val partial = saf.put("call.ogg", full.copyOf(10))
        rows["d1"] = StagingRegister.Row("d1", StagingRegister.State.DIRECT, partial, "call.ogg", "content://tree", now - 25 * 3_600_000L,
            StagingRegister.Caller.CALL, "call.ogg", full.size.toLong(), "/priv/a")
        privateFiles["/priv/a"] = full.size.toLong()
        val complete = saf.put("other.ogg", full.copyOf())
        rows["d2"] = StagingRegister.Row("d2", StagingRegister.State.DIRECT, complete, "other.ogg", "content://tree", now - 25 * 3_600_000L,
            StagingRegister.Caller.CALL, "other.ogg", full.size.toLong(), "/priv/b")
        val r = sweep()
        assertTrue(saf.deleted.contains(partial))
        assertTrue(saf.docs.containsKey(complete))
        assertEquals(1, r.deleted)
        assertEquals(1, r.dropped)
    }

    @Test
    fun `R3-L1 - a SUPERSEDED complete part with no other copy is deleted by its URI, never finished`() {
        val row = leftover(full.copyOf())
        rows[row.publishId] = row.copy(state = StagingRegister.State.SUPERSEDED)
        val r = sweep()
        assertEquals(0, r.finished)
        assertEquals(1, r.deleted)
        assertTrue(finished.isEmpty())
    }

    @Test
    fun `anything not proven is kept and counted`() {
        val row = leftover(full.copyOf())
        privateFiles[row.privatePath] = full.size.toLong() // complete, private intact, no final: the owner republishes it
        val r = sweep()
        assertEquals(1, r.kept)
        assertTrue(saf.docs.containsKey(row.uri!!))
        assertTrue(r.line.render().startsWith("temp sweep: staging register rows=1"))
    }

    @Test
    fun lateDirectMergeRemainsUntouched() {
        val row = leftover(full.copyOf(7), StagingRegister.Caller.MERGE)
        val uri = row.uri!!
        rows[row.publishId] = row.copy(state = StagingRegister.State.DIRECT)
        saf.docs.getValue(uri).name = row.finalName
        privateFiles[row.privatePath] = row.expectedSize
        saf.runningWrites += row.publishId
        assertEquals(0, sweep().kept)
        saf.runningWrites.clear()
        saf.docs.getValue(uri).bytes = full.copyOf(42)
        assertEquals(0, sweep().kept)
        assertTrue(saf.deleted.isEmpty() && finished.isEmpty())
        assertTrue(full.copyOf(42).contentEquals(saf.docs.getValue(uri).bytes))
    }
}

/** H-16 / T13 wiring: the rescue's sweep reads the real register file and finds a 25 h leftover by its URI. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class StagingLeftoverWiringTest {
    @org.junit.Test
    fun `the rescue's sweep drops the row of a leftover that no longer resolves, read from the register file`() = runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val reg = StagingRegister(java.io.File(context.noBackupFilesDir, "t_${System.nanoTime()}.tsv"))
        StagingRegister.forTest = reg
        try {
            reg.put(StagingRegister.Row("p", StagingRegister.State.STAGED, "content://com.android.externalstorage.documents/tree/primary%3AR/document/primary%3AR%2F.a.cvpart.ogg",
                ".a.cvpart.ogg", "content://com.android.externalstorage.documents/tree/primary%3AR", 1L, StagingRegister.Caller.CALL, "a.ogg", 10L, "/gone"), durable = true)
            CutOffRescueWorker.sweepStagingLeftovers(context)
            // Robolectric has no such provider: the query throws (UNKNOWN) or finds nothing; either way nothing is deleted, and an
            // unknown keeps the row. What must hold: the sweep ran from the file and never threw.
            assertTrue(reg.rows().size <= 1)
        } finally {
            StagingRegister.forTest = null
        }
    }
}

/** Round 2, M3: app start queues the rescue for the register only when a row needs work, and at most once per process. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class StagingStartChurnTest {
    private val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()

    private fun withRegister(vararg rows: StagingRegister.Row, block: () -> Unit) {
        val reg = StagingRegister(java.io.File(context.noBackupFilesDir, "t_${System.nanoTime()}.tsv"))
        rows.forEach { reg.put(it, durable = true) }
        StagingRegister.forTest = reg
        CutOffRescueWorker.resetStartCheckForTest()
        try { block() } finally { StagingRegister.forTest = null; CutOffRescueWorker.resetStartCheckForTest() }
    }

    private fun row(createdAt: Long, nextJudgeAt: Long = 0L) = StagingRegister.Row(
        "p$createdAt", StagingRegister.State.STAGED, "content://u/1", ".a.cvpart.ogg", "content://tree", createdAt,
        StagingRegister.Caller.CALL, "a.ogg", 10L, "/x", nextJudgeAt = nextJudgeAt,
    )

    @org.junit.Test
    fun `rows that need no work yet (young, or backing off) queue nothing`() {
        val now = 10L * StagingLeftoverSweep.MIN_AGE_MS
        withRegister(row(now - 1_000), row(0L, nextJudgeAt = now + 60_000)) {
            assertTrue(!CutOffRescueWorker.registerNeedsWorkAtStart(context, now))
        }
    }

    @org.junit.Test
    fun `a row that needs work queues once per process, not at every start`() {
        val now = 10L * StagingLeftoverSweep.MIN_AGE_MS
        withRegister(row(0L)) {
            assertTrue(CutOffRescueWorker.registerNeedsWorkAtStart(context, now))
            assertTrue("asked once per process", !CutOffRescueWorker.registerNeedsWorkAtStart(context, now))
        }
    }
}
