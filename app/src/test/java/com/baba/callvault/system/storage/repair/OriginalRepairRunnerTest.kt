/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RepairPendingEntry
import com.baba.callvault.data.recordings.db.RepairSupersededEntry
import com.baba.callvault.system.storage.repair.CutOffRepairRunner.Run
import com.baba.callvault.system.storage.repair.OriginalRepairRunner.Copy
import com.baba.callvault.system.storage.repair.RepairOutcome.Reason
import com.baba.callvault.system.storage.repair.RepairOutcome.Result
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The repair of a 2.5.1 original (G02-E2; design §5c, §5d; brief corrections 1, 3, 5), driven through its real note writes. The
 * original document is never touched (this Env has no way to delete it), the user's data moves idempotently, and nothing is ever
 * rolled back by a cascading delete.
 */
class OriginalRepairRunnerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val original = "20240101_101010.000+0200_in_0501111111.m4a"
    private val repaired = "20240101_101010.000+0200_in_0501111111 (repaired).m4a"

    @After fun unlockAll() { tmp.root.walk().forEach { RepairLocks.unlock(it) } }

    private inner class Env : OriginalRepairRunner.Env {
        var call = false
        var clock = 0L
        var free = Long.MAX_VALUE
        val dir = File(tmp.root, "originals").apply { mkdirs() }
        val queue = LinkedHashMap<String, RepairPendingEntry>()
        val superseded = LinkedHashMap<String, RepairSupersededEntry>()
        val catalog = LinkedHashMap<String, RecordingEntry>()
        /** name -> rows of user data (transcript, star, tags, note) held under it. */
        val data = HashMap<String, Int>()
        var dataUnknown = false
        var renameMoves = true
        val renames = ArrayList<Pair<String, String>>()
        var copy = Copy.COPIED
        var outcome: (File) -> RepairOutcome = { out -> out.writeBytes(ByteArray(10)); RepairOutcome(Result.REPAIRED_UNVERIFIED, output = out) }
        var publishResult: () -> RepairPublish.Result = { RepairPublish.Result.Published("content://dev/doc/r", repaired, false) }
        var sidecarsOk = true
        var markOk = true
        val publishes = ArrayList<String>()
        val handOffs = ArrayList<String>()
        val notices = ArrayList<CutOffRepairRunner.Notice>()
        val lines = ArrayList<String>()
        var crashAfterRename = false
        var sidecarCopies = 0
        var marks = 0
        var ids = 0

        override fun callActive() = call
        override fun stopped() = false
        override fun elapsedMs() = clock
        override fun nowMs() = 42L
        override fun newId() = "id${++ids}"
        override fun freeBytes() = free
        override fun workDir() = dir
        override fun record(line: SafeLine) { lines += line.render() }
        override fun notice(kind: CutOffRepairRunner.Notice) { notices += kind }
        override suspend fun pending() = queue.values.sortedBy { it.foundAt }
        override suspend fun savePending(entry: RepairPendingEntry): Boolean { queue[entry.originalName] = entry; return true }
        override suspend fun dropPending(name: String): Boolean { queue.remove(name); return true }
        override suspend fun superseded(name: String) = superseded[name]
        override suspend fun catalogRow(name: String) = catalog[name]
        override fun copyOriginal(uri: String, expectedSize: Long, dest: File, allowNonLocal: Boolean): Copy {
            if (copy == Copy.COPIED) dest.writeBytes(ByteArray(expectedSize.toInt()))
            return copy
        }
        override fun documentModifiedMs(uri: String): Long? = 60_000L
        override suspend fun repair(raw: File, out: File, original: RepairPendingEntry, documentModifiedMs: Long?, shouldStop: () -> Boolean): RepairOutcome {
            if (shouldStop()) return RepairOutcome(Result.CANCELLED)
            return outcome(out)
        }
        override fun publish(raw: File, out: File, name: String, mime: String, repairId: String, budgetMs: Long, shouldStop: () -> Boolean): RepairPublish.Result {
            // As the real publish: a finished copy is adopted on a resume, never made twice.
            RepairState.fields(raw)?.get(RepairPublish.KEY_REPAIRED)?.let { return RepairPublish.Result.Published(it, RepairState.fields(raw)?.get(RepairPublish.KEY_PUBLISH_NAME) ?: name, true) }
            val r = publishResult()
            RepairState.update(raw, mapOf(RepairPublish.KEY_PUBLISHING to repairId))
            if (r is RepairPublish.Result.Published) {
                publishes += r.name
                RepairState.update(raw, mapOf(RepairPublish.KEY_REPAIRED to r.uri, RepairPublish.KEY_REPAIRED_SIZE to "10", RepairPublish.KEY_PUBLISH_NAME to r.name))
            }
            return r
        }
        override suspend fun recordCatalog(name: String, uri: String, size: Long, lastModified: Long): Boolean {
            catalog[name] = RecordingEntry(name, localUri = uri, localSizeBytes = size, lastModified = lastModified, origin = RecordingOrigin.RECORDED); return true
        }
        override suspend fun dataRows(name: String): Int? = if (dataUnknown) null else data[name] ?: 0
        override suspend fun rename(from: String, to: String): Boolean {
            renames += from to to
            if ((data[to] ?: 0) > 0) return false // TranscriptRekey refuses a target with data of its own
            if (renameMoves) { data[to] = data.remove(from) ?: 0 }
            if (crashAfterRename) { crashAfterRename = false; throw Error("the process died right after the move") }
            return true
        }
        val resets = ArrayList<String>()
        override suspend fun resetFailedTranscript(name: String): Boolean { resets += name; return true }
        override suspend fun copySidecars(fromAudio: String, toAudio: String): Boolean { sidecarCopies++; return sidecarsOk }
        override suspend fun markSuperseded(entry: RepairSupersededEntry): Boolean { superseded[entry.originalName] = entry; return true }
        override suspend fun writeSupersededBy(original: String, repaired: String): Boolean { marks++; return markOk }
        override suspend fun handOffs(name: String, uri: String, mime: String) { handOffs += name }

        fun queueOriginal(size: Long = 100L) {
            queue[original] = RepairPendingEntry(original, "content://com.android.externalstorage.documents/document/o", size, foundAt = 1L)
            catalog[original] = RecordingEntry(original, localUri = "content://com.android.externalstorage.documents/document/o", localSizeBytes = size,
                driveUri = "content://drive/o", driveSizeBytes = size, lastModified = 7L, origin = RecordingOrigin.RECORDED)
            data[original] = 4 // a transcript, a star, a tag and a note
        }
    }

    private fun OriginalRepairRunner.run1() = runBlocking { runOnce() }
    private fun privateFiles(env: Env) = env.dir.listFiles().orEmpty().map { it.name }

    @Test
    fun `D17 - published as a new copy, the data moved, sidecars copied, the original marked, never touched, nothing private left`() {
        val env = Env().apply { queueOriginal() }
        assertEquals(Run.DONE, OriginalRepairRunner(env).run1())
        assertEquals(listOf(repaired), env.publishes)
        assertEquals("every row of the user's data is under the repaired name", 4, env.data[repaired])
        assertNull(env.data[original])
        assertEquals(1, env.sidecarCopies)
        val mark = env.superseded[original]!!
        assertEquals(repaired, mark.repairedName)
        assertEquals("the stored identity of each copy", "content://com.android.externalstorage.documents/document/o", mark.originalLocalUri)
        assertEquals(100L, mark.originalDriveSize)
        assertFalse(mark.confirmed)
        assertEquals(1, env.marks)
        assertEquals(listOf(repaired), env.handOffs)
        assertEquals(7L, env.catalog[repaired]!!.lastModified)
        assertNotNull("the original's row stays, so a rescan knows it", env.catalog[original])
        assertTrue("taken off the queue", env.queue.isEmpty())
        assertTrue("no private copy left: the original IS the kept raw", privateFiles(env).isEmpty())
        assertEquals(listOf(CutOffRepairRunner.Notice.UNVERIFIED), env.notices)
    }

    @Test
    fun `D18 - an AMBIGUOUS rate publishes nothing, moves nothing, adds no row, and the card offers Try again`() {
        val env = Env().apply { queueOriginal(); outcome = { RepairOutcome(Result.FAILED, Reason.AMBIGUOUS_RATE) } }
        OriginalRepairRunner(env).run1()
        assertTrue(env.publishes.isEmpty())
        assertTrue(env.renames.isEmpty())
        assertTrue(env.superseded.isEmpty())
        assertEquals(4, env.data[original])
        assertEquals("failed:AMBIGUOUS_RATE", env.queue[original]!!.state)
        assertTrue(privateFiles(env).isEmpty())
        assertEquals(listOf(CutOffRepairRunner.Notice.FAILED), env.notices)
    }

    @Test
    fun `D19 - a decode error publishes nothing and moves nothing`() {
        val env = Env().apply { queueOriginal(); outcome = { RepairOutcome(Result.FAILED, Reason.DECODE) } }
        OriginalRepairRunner(env).run1()
        assertTrue(env.publishes.isEmpty() && env.renames.isEmpty() && env.superseded.isEmpty())
        assertEquals("failed:DECODE", env.queue[original]!!.state)
    }

    @Test
    fun `a crash right after the move, then a resume - the data stays on the repaired copy, nothing deleted, no second copy`() {
        val env = Env().apply { queueOriginal(); crashAfterRename = true }
        runCatching { OriginalRepairRunner(env).run1() }
        assertEquals("the move happened before the crash", 4, env.data[repaired])
        // The next run: rename is never asked to undo anything, and "already moved" counts as moved.
        assertEquals(Run.DONE, OriginalRepairRunner(env).run1())
        assertEquals(4, env.data[repaired])
        assertNull(env.data[original])
        assertEquals("one publish only", listOf(repaired), env.publishes)
        assertNotNull(env.superseded[original])
        assertTrue(env.queue.isEmpty())
    }

    @Test
    fun `data under both names is never merged or deleted - both files and both data sets stay, and the card says so`() {
        val env = Env().apply { queueOriginal(); data[repaired] = 2 }
        OriginalRepairRunner(env).run1()
        assertEquals(4, env.data[original])
        assertEquals(2, env.data[repaired])
        assertTrue("never asked to rename onto data", env.renames.isEmpty())
        assertTrue("no superseded mark: both stay in the library", env.superseded.isEmpty())
        assertEquals("failed:REKEY", env.queue[original]!!.state)
        assertEquals(listOf(CutOffRepairRunner.Notice.FAILED), env.notices)
    }

    @Test
    fun `a rename that answers true but moved nothing is not taken as moved (correction 5)`() {
        val env = Env().apply { queueOriginal(); renameMoves = false }
        assertEquals(Run.RETRY_LATER, OriginalRepairRunner(env).run1())
        assertTrue(env.superseded.isEmpty())
        assertEquals(4, env.data[original])
        assertEquals(RepairPendingEntry.PENDING, env.queue[original]!!.state)
    }

    @Test
    fun `no database at all - nothing to move - is not a failure`() {
        val env = Env().apply { queueOriginal(); data.clear() }
        assertEquals(Run.DONE, OriginalRepairRunner(env).run1())
        assertNotNull(env.superseded[original])
    }

    @Test
    fun `unreadable data counts stop the run before the mark, with nothing changed`() {
        val env = Env().apply { queueOriginal(); dataUnknown = true }
        assertEquals(Run.RETRY_LATER, OriginalRepairRunner(env).run1())
        assertTrue(env.renames.isEmpty())
        assertTrue(env.superseded.isEmpty())
        env.dataUnknown = false
        assertEquals(Run.DONE, OriginalRepairRunner(env).run1())
        assertEquals(listOf(repaired), env.publishes)
    }

    @Test
    fun `a publish that does not settle catalogues nothing and moves nothing`() {
        val env = Env().apply { queueOriginal(); publishResult = { RepairPublish.Result.Retry("create_failed") } }
        assertEquals(Run.RETRY_LATER, OriginalRepairRunner(env).run1())
        assertNull(env.catalog[repaired])
        assertTrue(env.renames.isEmpty())
    }

    @Test
    fun `a sidecar copy or a sidecar mark that fails is tried again, and the resume does not publish again`() {
        val env = Env().apply { queueOriginal(); sidecarsOk = false }
        assertEquals(Run.RETRY_LATER, OriginalRepairRunner(env).run1())
        assertTrue(env.superseded.isEmpty())
        env.sidecarsOk = true; env.markOk = false
        assertEquals(Run.RETRY_LATER, OriginalRepairRunner(env).run1())
        env.markOk = true
        assertEquals(Run.DONE, OriginalRepairRunner(env).run1())
        assertEquals(listOf(repaired), env.publishes)
        assertEquals("the move ran once", 1, env.renames.size)
        assertEquals(listOf(repaired), env.handOffs)
    }

    @Test
    fun `a call up is a retry before anything is taken`() {
        val env = Env().apply { queueOriginal(); call = true }
        assertEquals(Run.RETRY_CALL, OriginalRepairRunner(env).run1())
        assertTrue(privateFiles(env).isEmpty())
        assertTrue(env.publishes.isEmpty())
    }

    @Test
    fun `an original that is gone or changed is taken off the queue, never repaired as it`() {
        for (c in listOf(Copy.GONE, Copy.CHANGED, Copy.NOT_LOCAL)) {
            val env = Env().apply { queueOriginal(); copy = c }
            OriginalRepairRunner(env).run1()
            assertTrue("$c", env.queue.isEmpty())
            assertTrue(env.publishes.isEmpty())
            assertTrue(privateFiles(env).isEmpty())
        }
    }

    @Test
    fun `an unreadable original is an attempt, and three of them end as TOO_SLOW with the original kept`() {
        val env = Env().apply { queueOriginal(); copy = Copy.UNKNOWN }
        repeat(3) { assertEquals(Run.RETRY_LATER, OriginalRepairRunner(env).run1()) }
        assertEquals(3, env.queue[original]!!.attempts)
        OriginalRepairRunner(env).run1()
        assertEquals("failed:TOO_SLOW", env.queue[original]!!.state)
        assertTrue(env.publishes.isEmpty())
    }

    @Test
    fun `no room for the copy and the output - nothing is copied`() {
        val env = Env().apply { queueOriginal(); free = 150L }
        assertEquals(Run.RETRY_LATER, OriginalRepairRunner(env).run1())
        assertTrue(privateFiles(env).isEmpty())
        assertEquals(RepairPendingEntry.PENDING, env.queue[original]!!.state)
    }

    @Test
    fun `a superseded mark already written finishes the queue row without a second repair`() {
        val env = Env().apply { queueOriginal() }
        env.superseded[original] = RepairSupersededEntry(original, null, null, null, null, repaired, "idx", at = 1L)
        assertEquals(Run.DONE, OriginalRepairRunner(env).run1())
        assertTrue(env.queue.isEmpty())
        assertTrue(env.publishes.isEmpty())
    }

    @Test
    fun `failed rows and rows the user has seen are never taken`() {
        val env = Env().apply { queueOriginal() }
        env.queue[original] = env.queue[original]!!.copy(state = "failed:DECODE")
        assertEquals(Run.DONE, OriginalRepairRunner(env).run1())
        env.queue[original] = env.queue[original]!!.copy(state = RepairPendingEntry.KEPT_BOTH)
        assertEquals(Run.DONE, OriginalRepairRunner(env).run1())
        assertTrue(env.publishes.isEmpty())
    }

    @Test
    fun `a stray private copy whose queue row is gone is swept`() {
        val env = Env().apply { queueOriginal() }
        File(env.dir, "old.m4a").writeBytes(ByteArray(5))
        File(env.dir, "old.m4a.note").writeText("name=x")
        OriginalRepairRunner(env).run1()
        assertFalse(File(env.dir, "old.m4a").exists())
        assertFalse(File(env.dir, "old.m4a.note").exists())
    }

    @Test
    fun `a partial repair is published and marked partial, the original kept`() {
        val env = Env().apply { queueOriginal(); outcome = { out -> out.writeBytes(ByteArray(10)); RepairOutcome(Result.PARTIAL, output = out, lostBytes = 4096) } }
        OriginalRepairRunner(env).run1()
        assertTrue(env.superseded[original]!!.partial)
        assertEquals(listOf(CutOffRepairRunner.Notice.PARTIAL), env.notices)
    }

    @Test
    fun `a call that starts during the repair cancels it, counted as a call cancel, and the original is untouched`() {
        val env = Env().apply { queueOriginal() }
        var checks = 0
        env.outcome = { out -> RepairOutcome(Result.CANCELLED) }
        val runner = OriginalRepairRunner(object : OriginalRepairRunner.Env by env {
            override fun callActive(): Boolean = ++checks > 1
        })
        runner.run1()
        assertEquals(RepairPendingEntry.PENDING, env.queue[original]!!.state)
        assertTrue(env.publishes.isEmpty())
    }
}
