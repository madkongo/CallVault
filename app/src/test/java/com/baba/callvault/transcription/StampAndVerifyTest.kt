/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscribeAgainBackup
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.data.transcripts.db.VerifyPendingEntry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §2.2 / §2.7 / §11 PreCheckTest, StampCheckTest and RunnerStoreVerifyTest, through the real runner and Room, with a
 * fake `DeleteStamps` reader standing in for G11-A2's table so its switch is proven now (brief correction 3).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StampAndVerifyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = TranscriptDatabase.get(context)
    private val dao get() = db.transcriptDao()

    /** The fake `text_delete_stamps`: newest TRANSCRIPT stamp id per name; [failing] makes every read throw. */
    private val stamps = mutableMapOf<String, Long>()
    private var failing = false

    @Before
    fun setUp() = runBlocking {
        FakeNativeAbort.install()
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        dao.allTranscripts().forEach { dao.deleteFor(it.displayName) }
        db.verifyPendingDao().all().forEach { db.verifyPendingDao().clear(it.displayName, it.runId) }
        DeleteStamps.tableOverrideForTest = true
        DeleteStamps.reader = object : DeleteStamps.Reader {
            override suspend fun newestId(context: Context, name: String, kind: DeleteStamps.Kind): Long? {
                check(!failing) { "unreadable" }
                return if (kind == DeleteStamps.Kind.TRANSCRIPT) stamps[name] else null
            }
            override suspend fun maxId(context: Context): Long? { check(!failing) { "unreadable" }; return stamps.values.maxOrNull() }
        }
    }

    @After
    fun tearDown() {
        DeleteStamps.tableOverrideForTest = null
        DeleteStamps.reader = null
        EngineRuns.clearForTest()
    }

    private suspend fun catalogued(name: String) =
        RecordingCatalog.recordLocal(context, name, "content://local/$name".toUri(), 10L, 100L)

    private suspend fun stored(name: String) = dao.observe(name).first()

    private var decodes = 0
    private fun runner(onDecode: suspend () -> Unit = {}) = TranscriptionRunner(
        context, audioDurationMs = { 60_000L }, onFinished = { _, _ -> },
    ) { _, _, _, _, _, _, _ -> decodes++; onDecode(); listOf(TranscriptSegment(0, 1000, "שלום עולם")) }

    private fun named(seq: Long = 0L, unread: Boolean = false) = RunRequest(RunKind.TAP, requestSeq = seq, requestSeqUnread = unread)

    // --- DeleteStamps ---

    @Test
    fun `below G11-A2's schema the stamps answer None and nothing is blocked`() = runBlocking {
        DeleteStamps.tableOverrideForTest = null
        stamps["a.ogg"] = 99

        assertEquals(DeleteStamps.None, DeleteStamps.newestId(context, "a.ogg", DeleteStamps.Kind.TRANSCRIPT))
        catalogued("a.ogg")
        runner().runBatch(MODEL, PATH, "he", listOf("a.ogg"), request = named())
        assertEquals(TranscriptState.DONE, stored("a.ogg")!!.transcript.state)
    }

    @Test
    fun `a stamp read that throws is Unread, never None`() = runBlocking {
        failing = true
        assertEquals(DeleteStamps.Unread, DeleteStamps.newestId(context, "a.ogg", DeleteStamps.Kind.TRANSCRIPT))
    }

    // --- pre-check (step 1b) ---

    @Test
    fun `a request read UNREAD is not run, decodes nothing and writes no row`() = runBlocking {
        catalogued("u.ogg")
        runner().runBatch(MODEL, PATH, "he", listOf("u.ogg"), request = named(unread = true))

        assertEquals(0, decodes)
        assertNull(stored("u.ogg"))
    }

    @Test
    fun `a stamp newer than the request is not run and creates no row`() = runBlocking {
        catalogued("n.ogg")
        stamps["n.ogg"] = 7
        runner().runBatch(MODEL, PATH, "he", listOf("n.ogg"), request = named(seq = 3))

        assertEquals(0, decodes)
        assertNull(stored("n.ogg"))
    }

    @Test
    fun `an unreadable store is not run, and the row waits queued with its reason`() = runBlocking {
        catalogued("x.ogg")
        dao.upsertTranscript(TranscriptEntry("x.ogg", TranscriptState.QUEUED, updatedAt = 1L))
        failing = true
        val r = runner()
        r.runBatch(MODEL, PATH, "he", listOf("x.ogg"), request = named())

        assertEquals(0, decodes)
        val row = stored("x.ogg")!!.transcript
        assertEquals(TranscriptState.QUEUED, row.state)
        assertEquals(RunPreCheck.STORE_UNREAD_REASON, row.errorMessage)
        assertTrue(r.systemStopped)
    }

    @Test
    fun `an unreadable store never creates a row for a name that has none`() = runBlocking {
        catalogued("norow.ogg")
        failing = true
        runner().runBatch(MODEL, PATH, "he", listOf("norow.ogg"), request = named())

        assertEquals(0, decodes)
        assertNull(stored("norow.ogg"))
    }

    @Test
    fun `a request with no sequence at all is 0, runs, and a newer stamp still blocks it`() = runBlocking {
        catalogued("legacy.ogg")
        runner().runBatch(MODEL, PATH, "he", listOf("legacy.ogg"), request = RunRequest(RunKind.TAP, requestSeq = 0L))
        assertEquals(TranscriptState.DONE, stored("legacy.ogg")!!.transcript.state)

        catalogued("legacy2.ogg")
        stamps["legacy2.ogg"] = 1
        runner().runBatch(MODEL, PATH, "he", listOf("legacy2.ogg"), request = RunRequest(RunKind.TAP, requestSeq = 0L))
        assertNull(stored("legacy2.ogg"))
    }

    @Test
    fun `settle - a wordless row is deleted only when no other request or live run exists`() = runBlocking {
        val token = RunToken(RunKind.TAP, "s.ogg", RunEngine.ON_DEVICE)
        dao.upsertTranscript(TranscriptEntry("s.ogg", TranscriptState.QUEUED, updatedAt = 1L))

        RunPreCheck.settle(context, dao, token) { true }
        assertNotNull("deleted a row another request owns", stored("s.ogg"))
        RunPreCheck.settle(context, dao, token) { null }
        assertNotNull("an unread work list deleted a row", stored("s.ogg"))
        EngineRuns.register(RunToken(RunKind.AFTER_CALL, "s.ogg", RunEngine.ON_DEVICE))
        RunPreCheck.settle(context, dao, token) { false }
        assertNotNull("deleted a row a live run owns", stored("s.ogg"))
        EngineRuns.clearForTest()
        RunPreCheck.settle(context, dao, token) { false }
        assertNull(stored("s.ogg"))
    }

    @Test
    fun `settle - a redo gets its finished row back, and no row stays no row`() = runBlocking {
        val token = RunToken(RunKind.TAP, "r.ogg", RunEngine.ON_DEVICE)
        dao.upsertTranscript(TranscriptEntry("r.ogg", TranscriptState.DONE, updatedAt = 5L))
        dao.replaceSegments("r.ogg", listOf(TranscriptSegmentEntry(displayName = "r.ogg", startMs = 0, endMs = 1, text = "old")))
        TranscribeAgainBackup.save(context, dao.findTranscript("r.ogg")!!)
        dao.upsertTranscript(TranscriptEntry("r.ogg", TranscriptState.RUNNING, updatedAt = 6L))

        RunPreCheck.settle(context, dao, token) { false }
        assertEquals(TranscriptState.DONE, stored("r.ogg")!!.transcript.state)

        val none = RunToken(RunKind.TAP, "gone.ogg", RunEngine.ON_DEVICE)
        RunPreCheck.settle(context, dao, none) { false }
        assertNull(stored("gone.ogg"))
    }

    // --- the store transaction (step 3.1, §2.7) ---

    @Test
    fun `a text delete after the request blocks the store, and the backup is not restored`() = runBlocking {
        catalogued("t.ogg")
        val r = runner(onDecode = {
            // The user deletes the text while the run decodes: G11 deletes the rows and the backup, and writes a stamp.
            dao.deleteFor("t.ogg"); TranscribeAgainBackup.clear(context, "t.ogg"); stamps["t.ogg"] = 10
        })
        r.runBatch(MODEL, PATH, "he", listOf("t.ogg"), request = named(seq = 4))

        assertNull("deleted text came back", stored("t.ogg"))
    }

    @Test
    fun `requested before the delete but claimed after it stores nothing`() = runBlocking {
        catalogued("c.ogg")
        // Requested at sequence 4; the text was deleted (stamp 5) while the request waited for the permit.
        stamps["c.ogg"] = 5
        runner().runBatch(MODEL, PATH, "he", listOf("c.ogg"), request = named(seq = 4))

        assertNull(stored("c.ogg"))
        assertEquals("a claim-time read would have decoded it", 0, decodes)
    }

    @Test
    fun `a stamp written before the request does not block it`() = runBlocking {
        catalogued("ok.ogg")
        stamps["ok.ogg"] = 3
        runner().runBatch(MODEL, PATH, "he", listOf("ok.ogg"), request = named(seq = 3))

        assertEquals(TranscriptState.DONE, stored("ok.ogg")!!.transcript.state)
    }

    @Test
    fun `the sweep reads the sequence when it reaches the recording`() = runBlocking {
        catalogued("sw.ogg")
        stamps["other.ogg"] = 8
        var seq = -1L
        val r = runner()
        r.onToken = { seq = it.requestSeq }
        r.runBatch(MODEL, PATH, "he", listOf("sw.ogg"))

        assertEquals(8L, seq)
        assertEquals(TranscriptState.DONE, stored("sw.ogg")!!.transcript.state)
    }

    @Test
    fun `a stamp read that throws inside the store stores nothing and leaves the row queued`() = runBlocking {
        catalogued("th.ogg")
        val r = runner(onDecode = { failing = true })
        r.runBatch(MODEL, PATH, "he", listOf("th.ogg"), request = named())

        val row = stored("th.ogg")!!
        assertEquals(TranscriptState.QUEUED, row.transcript.state)
        assertTrue(row.segments.isEmpty())
    }

    // --- verify (step 3.2) and settle (step 4) ---

    @Test
    fun `verify - a present recording clears the mark`() = runBlocking {
        catalogued("v.ogg")
        runner().runBatch(MODEL, PATH, "he", listOf("v.ogg"), request = named())

        assertEquals(TranscriptState.DONE, stored("v.ogg")!!.transcript.state)
        assertTrue(db.verifyPendingDao().all().isEmpty())
    }

    @Test
    fun `verify table`() = runBlocking {
        fun t(x: Interrupt? = null) = RunToken(RunKind.TAP, "a.ogg", RunEngine.ON_DEVICE).apply { x?.let(::interrupt) }
        var reads = 0
        assertEquals(RunStore.Verdict.KEEP, RunStore.verdict(t()) { true })
        assertEquals(RunStore.Verdict.UNDO, RunStore.verdict(t(Interrupt.Delete(Interrupt.Delete.Scope.TEXT))) { true })
        assertEquals(RunStore.Verdict.UNDO, RunStore.verdict(t()) { false })
        assertEquals(RunStore.Verdict.KEEP, RunStore.verdict(t(Interrupt.SystemStop("x"))) { true })
        assertEquals(RunStore.Verdict.KEEP, RunStore.verdict(t(Interrupt.Yield(YieldReason.CALL))) { true })
        assertEquals(RunStore.Verdict.KEEP_PENDING, RunStore.verdict(t()) { reads++; null })
        assertEquals("the catalog was not asked three times", 3, reads)
    }

    @Test
    fun `verify - a delete during the store undoes this run's rows and never restores`() = runBlocking {
        catalogued("del.ogg")
        val token = RunToken(RunKind.TAP, "del.ogg", RunEngine.ON_DEVICE)
        val result = RunStore.store(context, token, listOf(TranscriptSegmentEntry(displayName = "del.ogg", startMs = 0, endMs = 1, text = "x"))) {
            TranscriptEntry("del.ogg", TranscriptState.DONE, updatedAt = it)
        } as RunStore.Stored
        TranscribeAgainBackup.save(context, TranscriptEntry("del.ogg", TranscriptState.DONE, updatedAt = 1L))
        token.interrupt(Interrupt.Delete(Interrupt.Delete.Scope.RECORDING))

        assertFalse(RunStore.verify(context, token, result))

        assertNull(stored("del.ogg"))
        assertNull(TranscribeAgainBackup.peek(context, "del.ogg"))
        assertTrue(db.verifyPendingDao().all().isEmpty())
    }

    @Test
    fun `settle - present clears, absent undoes only that run, unread keeps`() = runBlocking {
        suspend fun storedRow(name: String, at: Long, runId: Long) {
            dao.upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, updatedAt = at))
            dao.replaceSegments(name, listOf(TranscriptSegmentEntry(displayName = name, startMs = 0, endMs = 1, text = "w")))
            db.verifyPendingDao().insert(VerifyPendingEntry(name, runId, at, 0L))
        }
        storedRow("here.ogg", 10L, 1L)
        storedRow("gone.ogg", 11L, 2L)
        storedRow("unknown.ogg", 12L, 3L)
        storedRow("later.ogg", 13L, 4L)
        // A later run re-stored later.ogg after the mark: its rows must survive the old mark's undo.
        dao.upsertTranscript(TranscriptEntry("later.ogg", TranscriptState.DONE, updatedAt = 99L))
        val answers = mapOf("here.ogg" to true, "gone.ogg" to false, "unknown.ogg" to null, "later.ogg" to false)

        RunStore.settlePending(context) { answers.getValue(it) }

        assertNotNull(stored("here.ogg"))
        assertNull(stored("gone.ogg"))
        assertNotNull(stored("unknown.ogg"))
        assertNotNull("a later run's rows were undone", stored("later.ogg"))
        assertEquals(listOf("unknown.ogg"), db.verifyPendingDao().all().map { it.displayName })
    }

    @Test
    fun `settle - a stamp newer than the run's request undoes it`() = runBlocking {
        dao.upsertTranscript(TranscriptEntry("st.ogg", TranscriptState.DONE, updatedAt = 10L))
        db.verifyPendingDao().insert(VerifyPendingEntry("st.ogg", 1L, 10L, 2L))
        stamps["st.ogg"] = 3

        RunStore.settlePending(context) { true }

        assertNull(stored("st.ogg"))
    }

    private companion object {
        const val MODEL = "small-q5_1"
        const val PATH = "/models/small.bin"
    }
}
