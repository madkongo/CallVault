package com.baba.callvault.system.storage.repair

import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.WaitingNote
import com.baba.callvault.system.storage.repair.CutOffRepairRunner.Run
import com.baba.callvault.system.storage.repair.RepairOutcome.Result
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The serial worker's run (§4a, §5d; RepairQueueTest, RepairAttemptCapTest, RepairSingleFlightTest, the D-rows the runner owns).
 * The queue is the waiting notes on disk; the runner is driven through its real note writes.
 */
class CutOffRepairRunnerTest {
    private fun CutOffRepairRunner.run1() = kotlinx.coroutines.runBlocking { runOnce() }

    @get:Rule val tmp = TemporaryFolder()

    @After fun unlockAll() { tmp.root.walk().forEach { RepairLocks.unlock(it) } }

    private inner class Env(var outcome: (File, File) -> RepairOutcome = { _, out -> out.writeBytes(ByteArray(10)); RepairOutcome(Result.REPAIRED, output = out, rawDeletableAfterPublish = true) }) : CutOffRepairRunner.Env {
        var call = false
        var callAfterChecks = Int.MAX_VALUE
        var checks = 0
        var clock = 0L
        var free = Long.MAX_VALUE
        var stopped = false
        val waiting = File(tmp.root, "waiting").apply { mkdirs() }
        val repaired = ArrayList<String>()
        val published = ArrayList<String>()
        val handed = ArrayList<String>()
        val notices = ArrayList<CutOffRepairRunner.Notice>()
        val lines = ArrayList<String>()
        var publishResult: (File) -> RepairPublish.Result = { RepairPublish.Result.Published("content://x/${it.name}", "n.m4a", false) }
        var kicks = 0
        override fun callActive(): Boolean { checks++; return call || checks > callAfterChecks }
        override fun adoptUnfinished() = Unit
        override fun waitingFiles(): List<File> = waiting.listFiles().orEmpty().filter { it.name.endsWith(".tmp") && !it.name.endsWith(".note.tmp") }
        override fun isLive(file: File) = false
        override fun freeBytes() = free
        override fun elapsedMs() = clock
        override fun repairDir() = File(tmp.root, "repair").apply { mkdirs() }
        override suspend fun repair(raw: File, out: File, shouldStop: () -> Boolean): RepairOutcome {
            repaired += raw.name
            if (shouldStop()) return RepairOutcome(Result.CANCELLED)
            return outcome(raw, out)
        }
        var lastBudget = 0L
        override fun publish(raw: File, out: File, name: String, mime: String, repairId: String, budgetMs: Long, shouldStop: () -> Boolean): RepairPublish.Result {
            lastBudget = budgetMs
            val r = publishResult(raw)
            // As the real publish does, the intent is committed before anything is created.
            RepairState.update(raw, mapOf(RepairPublish.KEY_PUBLISHING to repairId))
            if (r is RepairPublish.Result.Published) {
                published += raw.name
                RepairState.update(raw, mapOf(RepairPublish.KEY_REPAIRED to r.uri, RepairPublish.KEY_REPAIRED_SIZE to "10"))
            }
            return r
        }
        override suspend fun afterPublished(raw: File, uri: String, name: String, mime: String) { handed += raw.name }
        override fun notice(kind: CutOffRepairRunner.Notice) { notices += kind }
        override fun stopped() = stopped
        override fun newId() = "id${repaired.size}"
        override fun record(line: SafeLine) { lines += line.render() }
        override fun kickPublisher() { kicks++ }
        var failDeletes = 0
        var failStates = 0
        override fun deleteRaw(raw: File): Boolean = if (failDeletes-- > 0) false else RepairState.deleteRaw(raw)
        override fun setState(raw: File, state: String): Boolean = if (failStates-- > 0) false else RepairState.update(raw, mapOf(RepairState.KEY to state))

        fun raw(n: Int, state: String? = RepairState.PENDING, mtime: Long = n * 1000L): File {
            val f = File(waiting, "rec_wait_$n.tmp").apply { writeBytes(ByteArray(100)); setLastModified(mtime) }
            WaitingNote.write(f, WaitingNote(StagingNote("none", "call$n.m4a", "audio/mp4a-latm", 1L), null), durable = false)
            if (state != null) RepairState.update(f, mapOf(RepairState.KEY to state))
            f.setLastModified(mtime)
            return f
        }
    }

    @Test
    fun `a call up means retry before anything is taken`() {
        val env = Env().apply { call = true }
        env.raw(1)
        assertEquals(Run.RETRY_CALL, CutOffRepairRunner(env).run1())
        assertTrue(env.repaired.isEmpty())
    }

    @Test
    fun `each run takes the oldest pending, unlocked raw from the notes, one per run`() {
        val env = Env()
        env.raw(2, mtime = 5_000); env.raw(1, mtime = 1_000); env.raw(3, state = RepairState.UNVERIFIED, mtime = 100)
        assertEquals(Run.MORE, CutOffRepairRunner(env).run1())
        assertEquals(listOf("rec_wait_1.tmp"), env.repaired)
        assertEquals(Run.DONE, CutOffRepairRunner(env).run1())
        assertEquals(listOf("rec_wait_1.tmp", "rec_wait_2.tmp"), env.repaired)
    }

    @Test
    fun `single flight - a raw locked by another repair is skipped with a busy line, never repaired twice`() {
        val env = Env()
        val r = env.raw(1)
        assertTrue(RepairLocks.tryLock(r))
        // A locked raw is not takeable, so nothing is pending for this run: DONE, never MORE (no immediate re-kick, H1). The holder
        // finishes it; the race where the lock is taken between the listing and tryLock answers RETRY_LATER.
        assertEquals(Run.DONE, CutOffRepairRunner(env).run1())
        assertTrue(env.repaired.isEmpty())
        RepairLocks.unlock(r)
        CutOffRepairRunner(env).run1()
        CutOffRepairRunner(env).run1()
        assertEquals(listOf("rec_wait_1.tmp"), env.repaired)
        assertEquals(1, env.published.size)
    }

    @Test
    fun `D3 - a lossless repair is published, handed off once, and only then the raw, its note and journal go`() {
        val env = Env()
        val r = env.raw(1)
        val j = com.baba.callvault.media.journal.AacJournal.fileFor(r).apply { writeText("j") }
        CutOffRepairRunner(env).run1()
        assertFalse(r.exists()); assertFalse(StagingNote.fileFor(r).exists()); assertFalse(j.exists())
        assertEquals(listOf("rec_wait_1.tmp"), env.handed)
        assertEquals(listOf(CutOffRepairRunner.Notice.REPAIRED), env.notices)
    }

    @Test
    fun `D17 and D5 - published, raw kept with its state, never deleted by time (365 days later still there)`() {
        for ((res, state) in listOf(Result.REPAIRED_UNVERIFIED to RepairState.UNVERIFIED, Result.PARTIAL to RepairState.PARTIAL)) {
            val env = Env({ _, out -> out.writeBytes(ByteArray(5)); RepairOutcome(res, output = out) })
            val r = env.raw(res.ordinal + 10)
            CutOffRepairRunner(env).run1()
            assertTrue(r.exists())
            assertEquals(state, RepairState.state(r))
            env.clock += 365L * 24 * 3600 * 1000
            repeat(3) { CutOffRepairRunner(env).run1() }
            assertTrue(r.exists())
            assertEquals(1, env.published.size)
        }
    }

    @Test
    fun `D6 D18 D19 - failed keeps the raw with the reason, nothing published, one notice`() {
        val env = Env({ _, _ -> RepairOutcome(Result.FAILED, RepairOutcome.Reason.AMBIGUOUS_RATE) })
        val r = env.raw(1)
        CutOffRepairRunner(env).run1()
        assertTrue(r.exists())
        assertEquals("failed:AMBIGUOUS_RATE", RepairState.state(r))
        assertTrue(env.published.isEmpty())
        assertEquals(listOf(CutOffRepairRunner.Notice.FAILED), env.notices)
        CutOffRepairRunner(env).run1()
        assertEquals(1, env.repaired.size) // awaiting the user: never retried by itself
    }

    @Test
    fun `D8 - no audio removes the raw`() {
        val env = Env({ _, _ -> RepairOutcome(Result.NO_AUDIO) })
        val r = env.raw(1)
        CutOffRepairRunner(env).run1()
        assertFalse(r.exists())
    }

    @Test
    fun `attempt cap - two stops and one timeout give TOO_SLOW, ten call cancels count as two attempts`() {
        val env = Env({ _, out -> out.writeBytes(ByteArray(1)); RepairOutcome(Result.REPAIRED, output = out, rawDeletableAfterPublish = true) })
        val r = env.raw(1)
        val runner = CutOffRepairRunner(env)
        runner.onStopped(r); runner.onStopped(r)
        // A timeout: the bound passes before the repair's first check.
        env.outcome = { _, _ -> RepairOutcome(Result.CANCELLED) }
        val slow = object : CutOffRepairRunner.Env by env {
            override fun elapsedMs(): Long { env.clock += CutOffRepairRunner.REPAIR_BOUND_MS + 1; return env.clock }
        }
        CutOffRepairRunner(slow).run1()
        assertEquals("3", RepairState.fields(r)!![RepairState.KEY_ATTEMPTS])
        CutOffRepairRunner(env).run1()
        assertEquals("failed:TOO_SLOW", RepairState.state(r))

        val env2 = Env()
        val r2 = env2.raw(2)
        RepairState.update(r2, mapOf(RepairState.KEY_CALL_CANCELS to "10"))
        assertEquals(2, RepairState.countedAttempts(RepairState.fields(r2)!!))
    }

    @Test
    fun `D12 - a call starting mid-repair cancels it, counted as a call cancel, the output deleted`() {
        val env = Env().apply { callAfterChecks = 1 }
        val r = env.raw(1)
        CutOffRepairRunner(env).run1()
        assertEquals("1", RepairState.fields(r)!![RepairState.KEY_CALL_CANCELS])
        assertTrue(r.exists())
        assertEquals(0, File(tmp.root, "repair").listFiles().orEmpty().size)
    }

    @Test
    fun `D13 - too little space starts nothing`() {
        val env = Env().apply { free = 50 }
        val r = env.raw(1)
        CutOffRepairRunner(env).run1()
        assertTrue(env.repaired.isEmpty())
        assertEquals(RepairState.PENDING, RepairState.state(r))
    }

    @Test
    fun `D14 - a publish that is not settled keeps the raw pending and the output for the resume`() {
        val env = Env().apply { publishResult = { RepairPublish.Result.Retry("create_failed") } }
        val r = env.raw(1)
        CutOffRepairRunner(env).run1()
        assertTrue(r.exists())
        assertEquals(RepairState.PENDING, RepairState.state(r))
        assertTrue(File(tmp.root, "repair/rep_id0.tmp").exists())
        // D20: the next run resumes the publish without repairing again.
        env.publishResult = { RepairPublish.Result.Published("content://x/1", "call1.m4a", true) }
        CutOffRepairRunner(env).run1()
        assertEquals(1, env.repaired.size)
        assertFalse(r.exists())
    }

    @Test
    fun `D20 - a crash after repaired= but before the raw delete finishes without a second publish or hand-off`() {
        val env = Env()
        val r = env.raw(1)
        RepairState.update(r, mapOf(RepairState.KEY_ID to "old", CutOffRepairRunner.KEY_KIND to "REPAIRED", RepairPublish.KEY_REPAIRED to "content://x/1", RepairState.KEY_HANDED_OFF to "1"))
        CutOffRepairRunner(env).run1()
        assertTrue(env.repaired.isEmpty())
        assertTrue(env.handed.isEmpty())
        assertFalse(r.exists())
    }

    @Test
    fun `PLAYS_AS_IS hands the raw to the waiting publisher unchanged`() {
        val env = Env({ _, _ -> RepairOutcome(Result.PLAYS_AS_IS) })
        val r = env.raw(1)
        CutOffRepairRunner(env).run1()
        assertTrue(r.exists())
        assertNull(RepairState.state(r))
        assertEquals(1, env.kicks)
    }

    @Test
    fun `D15 - a raw that changed during the repair is not published`() {
        val env = Env({ raw, out -> raw.appendBytes(ByteArray(7)); out.writeBytes(ByteArray(1)); RepairOutcome(Result.REPAIRED, output = out, rawDeletableAfterPublish = true) })
        val r = env.raw(1)
        CutOffRepairRunner(env).run1()
        assertTrue(r.exists())
        assertTrue(env.published.isEmpty())
    }

    // ---- H1 (Kotlin review): an early return without progress is RETRY_LATER, never MORE (no back-to-back self-kick) ----

    @Test
    fun `no space is RETRY_LATER even with more raws pending`() {
        val env = Env().apply { free = 50 }
        env.raw(1); env.raw(2)
        assertEquals(Run.RETRY_LATER, CutOffRepairRunner(env).run1())
    }

    @Test
    fun `a publish that did not settle is RETRY_LATER`() {
        val env = Env().apply { publishResult = { RepairPublish.Result.Retry("folder_not_usable") } }
        env.raw(1); env.raw(2)
        assertEquals(Run.RETRY_LATER, CutOffRepairRunner(env).run1())
    }

    @Test
    fun `a raw that changed during the repair is RETRY_LATER`() {
        val env = Env({ raw, out -> raw.appendBytes(ByteArray(7)); out.writeBytes(ByteArray(1)); RepairOutcome(Result.REPAIRED, output = out, rawDeletableAfterPublish = true) })
        env.raw(1); env.raw(2)
        assertEquals(Run.RETRY_LATER, CutOffRepairRunner(env).run1())
    }

    @Test
    fun `a note that cannot be written is RETRY_LATER`() {
        val env = Env()
        val r = env.raw(1); env.raw(2)
        env.waiting.setWritable(false) // the atomic note write (temp + rename) fails in this directory
        try {
            assertEquals(Run.RETRY_LATER, CutOffRepairRunner(env).run1())
        } finally {
            env.waiting.setWritable(true)
        }
        assertEquals(RepairState.PENDING, RepairState.state(r))
    }

    @Test
    fun `progress with more pending is MORE, progress with none is DONE`() {
        val env = Env({ _, _ -> RepairOutcome(Result.FAILED, RepairOutcome.Reason.DECODE) })
        env.raw(1); env.raw(2)
        assertEquals(Run.MORE, CutOffRepairRunner(env).run1())
        assertEquals(Run.DONE, CutOffRepairRunner(env).run1())
    }

    // ---- Kotlin L1 (r1b): a last step that fails is no progress, and the notice is posted once per repair id ----

    @Test
    fun `REPAIRED whose raw cannot be removed is RETRY_LATER, the notice posted once across retries`() {
        val env = Env().apply { failDeletes = 1 }
        val r = env.raw(1)
        assertEquals(Run.RETRY_LATER, CutOffRepairRunner(env).run1())
        assertTrue(r.exists())
        assertEquals(Run.DONE, CutOffRepairRunner(env).run1()) // resumed: removed now
        assertTrue(!r.exists())
        assertEquals(listOf(CutOffRepairRunner.Notice.REPAIRED), env.notices)
        assertEquals(1, env.repaired.size)
    }

    @Test
    fun `UNVERIFIED whose state cannot be written is RETRY_LATER, the notice posted once`() {
        val env = Env({ _, out -> out.writeBytes(ByteArray(5)); RepairOutcome(Result.REPAIRED_UNVERIFIED, output = out) }).apply { failStates = 1 }
        val r = env.raw(1)
        assertEquals(Run.RETRY_LATER, CutOffRepairRunner(env).run1())
        assertEquals(RepairState.PENDING, RepairState.state(r))
        CutOffRepairRunner(env).run1()
        assertEquals(RepairState.UNVERIFIED, RepairState.state(r))
        assertEquals(listOf(CutOffRepairRunner.Notice.UNVERIFIED), env.notices)
        assertEquals(1, env.repaired.size) // the resume never repairs again
    }
}
