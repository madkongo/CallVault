/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.recordings.db.RecordingOrigin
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
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §2.2 / §2.7 / §11 PreCheckTest, StampCheckTest and RunnerStoreVerifyTest, through the real runner and Room, now against
 * G11-A2's real `text_delete_stamps` table and Room reader (only the "read throws" switch is a wrapper around it).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StampAndVerifyTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = TranscriptDatabase.get(context)
    private val dao get() = db.transcriptDao()

    /**
     * The REAL `text_delete_stamps` (G11-A2 switched this test from G10-A's fake table to it): `stamps[name] = id` writes a
     * TRANSCRIPT stamp with that id. [failing] makes every read through the installed reader throw.
     */
    private val stamps = object {
        operator fun set(name: String, id: Long) = db.openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO text_delete_stamps (id, displayName, kind, createdAt) VALUES (?, ?, 'transcript', 0)", arrayOf<Any>(id, name),
        )
    }
    private var failing = false

    @Before
    fun setUp() = runBlocking {
        FakeNativeAbort.install()
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        dao.allTranscripts().forEach { dao.deleteFor(it.displayName) }
        db.verifyPendingDao().all().forEach { db.verifyPendingDao().clear(it.displayName, it.runId) }
        com.baba.callvault.data.transcripts.TextDeleteTestKit.clearTables(context)
        DeleteStamps.reader = object : DeleteStamps.Reader {
            override suspend fun newestId(context: Context, name: String, kind: DeleteStamps.Kind): Long? {
                check(!failing) { "unreadable" }
                return DeleteStamps.RoomReader.newestId(context, name, kind)
            }
            override suspend fun maxId(context: Context): Long? { check(!failing) { "unreadable" }; return DeleteStamps.RoomReader.maxId(context) }
        }
    }

    @After
    fun tearDown() {
        com.baba.callvault.data.transcripts.TextDeleteTestKit.reset(context)
        DeleteStamps.tableOverrideForTest = null
        EngineRuns.clearForTest()
    }

    private suspend fun catalogued(name: String) =
        RecordingCatalog.recordLocal(context, name, "content://local/$name".toUri(), 10L, 100L, origin = RecordingOrigin.RECORDED)

    private suspend fun stored(name: String) = dao.observe(name).first()

    private var decodes = 0
    private fun runner(onDecode: suspend () -> Unit = {}) = TranscriptionRunner(
        context, audioDurationMs = { 60_000L }, onFinished = { _, _ -> },
    ) { _, _, _, _, _, _, _ -> decodes++; onDecode(); listOf(TranscriptSegment(0, 1000, "שלום עולם")) }

    private fun named(seq: Long = 0L, unread: Boolean = false) = RunRequest(RunKind.TAP, requestSeq = seq, requestSeqUnread = unread)

    // --- DeleteStamps ---

    @Test
    fun `below G11-A2's schema the stamps answer None and nothing is blocked`() = runBlocking {
        DeleteStamps.tableOverrideForTest = false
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
        // "No catalog row" is not evidence of deletion (r2 H1g): kept, pending.
        assertEquals(RunStore.Verdict.KEEP_PENDING, RunStore.verdict(t()) { false })
        assertEquals(RunStore.Verdict.KEEP, RunStore.verdict(t(), contains = { false }, hiddenPart = { true }))
        assertEquals(RunStore.Verdict.PARK, RunStore.verdict(t(), contains = { false }, forgotten = { true }))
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

        assertEquals(RunStore.Outcome.UNDONE, RunStore.verify(context, token, result))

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

        RunStore.settlePending(context, contains = { answers.getValue(it) }, hiddenPart = { false }, forgottenKey = { _, _ -> null }, afterConfirmed = {})

        assertNotNull(stored("here.ogg"))
        assertNotNull("no catalog row is not a delete (r2 H1g)", stored("gone.ogg"))
        assertNotNull(stored("unknown.ogg"))
        assertNotNull("a later run's rows were undone", stored("later.ogg"))
        assertEquals(setOf("gone.ogg", "unknown.ogg", "later.ogg"), db.verifyPendingDao().all().map { it.displayName }.toSet())
    }

    @Test
    fun `settle - a stamp newer than the run's request undoes it`() = runBlocking {
        dao.upsertTranscript(TranscriptEntry("st.ogg", TranscriptState.DONE, updatedAt = 10L))
        db.verifyPendingDao().insert(VerifyPendingEntry("st.ogg", 1L, 10L, 2L))
        stamps["st.ogg"] = 3

        RunStore.settlePending(context, contains = { true }, hiddenPart = { false }, forgottenKey = { _, _ -> null }, afterConfirmed = {})

        assertNull(stored("st.ogg"))
    }

    // --- r2 H1g: positive evidence only ---

    private fun forgottenRecord(name: String, atMs: Long): String {
        val key = "forgotten:${java.util.UUID.randomUUID()}:$name"
        val json = org.json.JSONObject().put("name", name).put("size", 10L).put("modified", 100L)
            .put("fingerprint", org.json.JSONObject.NULL).put("at", atMs)
        context.getSharedPreferences("cv_forgotten_recordings", Context.MODE_PRIVATE).edit().putString(key, json.toString()).commit()
        return key
    }

    @Test
    fun `verify parks the rows with a ForgottenRecordings record made after the request, and only such a record`() = runBlocking {
        catalogued("vanished.ogg")
        var key = ""
        runner(onDecode = { RecordingCatalog.forgetName(context, "vanished.ogg"); key = forgottenRecord("vanished.ogg", System.currentTimeMillis() + 1) })
            .runBatch(MODEL, PATH, "he", listOf("vanished.ogg"), request = named())

        assertNull("a later file named vanished.ogg would inherit the rows", stored("vanished.ogg"))
        assertEquals(listOf("שלום עולם"), stored(key)!!.segments.map { it.text })

        catalogued("old.ogg")
        forgottenRecord("old.ogg", 1L) // a record from long before this request
        runner(onDecode = { RecordingCatalog.forgetName(context, "old.ogg") })
            .runBatch(MODEL, PATH, "he", listOf("old.ogg"), request = named())

        assertEquals("a stale record parked a new run", TranscriptState.DONE, stored("old.ogg")!!.transcript.state)
        assertTrue(db.verifyPendingDao().all().any { it.displayName == "old.ogg" })
    }

    @Test
    fun `a catalog re-seed during the store never undoes a finished transcribe-again`() = runBlocking {
        catalogued("re.ogg")
        dao.upsertTranscript(TranscriptEntry("re.ogg", TranscriptState.DONE, updatedAt = 5L))
        dao.replaceSegments("re.ogg", listOf(TranscriptSegmentEntry(displayName = "re.ogg", startMs = 0, endMs = 1, text = "old")))
        TranscribeAgainBackup.save(context, dao.findTranscript("re.ogg")!!)
        dao.upsertTranscript(TranscriptEntry("re.ogg", TranscriptState.QUEUED, updatedAt = 6L))
        // The catalog is dropped and not yet re-seeded while the redo decodes: no row, but nothing was deleted.
        val r = runner(onDecode = { RecordingCatalog.forgetName(context, "re.ogg") })

        r.runBatch(MODEL, PATH, "he", listOf("re.ogg"), request = named())

        val row = stored("re.ogg")!!
        assertEquals(TranscriptState.DONE, row.transcript.state)
        assertEquals(listOf("שלום עולם"), row.segments.map { it.text })
        assertEquals("the verify stays pending until the recording is confirmed", listOf("re.ogg"), db.verifyPendingDao().all().map { it.displayName })
    }

    @Test
    fun `settle - a hidden merge part is present, and an import's audio goes only once its verify clears`() = runBlocking {
        dao.upsertTranscript(TranscriptEntry("part.ogg", TranscriptState.DONE, updatedAt = 10L))
        db.verifyPendingDao().insert(VerifyPendingEntry("part.ogg", 1L, 10L, 0L))
        dao.upsertTranscript(TranscriptEntry("import.ogg", TranscriptState.DONE, updatedAt = 11L))
        db.verifyPendingDao().insert(VerifyPendingEntry("import.ogg", 2L, 11L, 0L))
        val audioDeleted = mutableListOf<String>()
        var importPresent = false

        RunStore.settlePending(context, contains = { if (it == "import.ogg") importPresent else false },
            hiddenPart = { it == "part.ogg" }, forgottenKey = { _, _ -> null }, afterConfirmed = { audioDeleted += it })

        assertNotNull(stored("part.ogg"))
        assertEquals(listOf("import.ogg"), db.verifyPendingDao().all().map { it.displayName })
        assertTrue("an import lost its audio while its verify was pending", "import.ogg" !in audioDeleted)

        importPresent = true
        RunStore.settlePending(context, contains = { if (it == "import.ogg") importPresent else false },
            hiddenPart = { false }, forgottenKey = { _, _ -> null }, afterConfirmed = { audioDeleted += it })

        assertEquals(listOf("part.ogg", "import.ogg"), audioDeleted)
        assertTrue(db.verifyPendingDao().all().isEmpty())
    }

    @Test
    fun `settle - a forgotten file is positive evidence and the rows move into its parked record`() = runBlocking {
        dao.upsertTranscript(TranscriptEntry("lost.ogg", TranscriptState.DONE, updatedAt = 12L))
        dao.replaceSegments("lost.ogg", listOf(TranscriptSegmentEntry(displayName = "lost.ogg", startMs = 0, endMs = 1, text = "w")))
        db.verifyPendingDao().insert(VerifyPendingEntry("lost.ogg", 3L, 12L, 0L))
        val key = "forgotten:test:lost.ogg"

        RunStore.settlePending(context, contains = { false }, hiddenPart = { false }, forgottenKey = { _, _ -> key }, afterConfirmed = {})

        assertNull("a later file named lost.ogg would inherit the rows", stored("lost.ogg"))
        assertEquals(listOf("w"), stored(key)!!.segments.map { it.text })
        assertTrue(db.verifyPendingDao().all().isEmpty())
    }

    @Test
    fun `settle - the forgotten-record lookup is read once per mark`() = runBlocking {
        dao.upsertTranscript(TranscriptEntry("once.ogg", TranscriptState.DONE, updatedAt = 12L))
        db.verifyPendingDao().insert(VerifyPendingEntry("once.ogg", 3L, 12L, 0L))
        var reads = 0

        RunStore.settlePending(context, contains = { false }, hiddenPart = { false }, forgottenKey = { _, _ -> reads++; "forgotten:test:once.ogg" }, afterConfirmed = {})

        assertEquals(1, reads)
    }

    @Test
    fun `settle - a park whose stored row was replaced clears the mark and moves nothing`() = runBlocking {
        dao.upsertTranscript(TranscriptEntry("moved.ogg", TranscriptState.DONE, updatedAt = 99L))
        db.verifyPendingDao().insert(VerifyPendingEntry("moved.ogg", 3L, 12L, 0L))

        RunStore.settlePending(context, contains = { false }, hiddenPart = { false }, forgottenKey = { _, _ -> "forgotten:test:moved.ogg" }, afterConfirmed = {})

        assertNotNull("the newer row stays under its name", stored("moved.ogg"))
        assertNull(stored("forgotten:test:moved.ogg"))
        assertTrue(db.verifyPendingDao().all().isEmpty())
    }

    @Test
    fun `verify stops at the first decisive read`() = runBlocking {
        val reads = ArrayDeque(listOf<Boolean?>(true, false, false))
        var asked = 0
        val v = RunStore.verdict(RunToken(RunKind.TAP, "a.ogg", RunEngine.ON_DEVICE), contains = { asked++; reads.removeFirst() })

        assertEquals(RunStore.Verdict.KEEP, v)
        assertEquals(1, asked)
    }

    @Test
    fun `a sweep whose sequence could not be read retries silently and a tap is told`() = runBlocking {
        val told = mutableListOf<String>()
        fun r() = TranscriptionRunner(context, audioDurationMs = { 60_000L }, onFinished = { n, _ -> told += n }) { _, _, _, _, _, _, _ -> decodes++; emptyList() }
        catalogued("sweep.ogg"); catalogued("tap.ogg")
        failing = true

        val sweep = r(); sweep.runBatch(MODEL, PATH, "he", listOf("sweep.ogg"))
        failing = false
        r().runBatch(MODEL, PATH, "he", listOf("tap.ogg"), request = named(unread = true))

        assertEquals(0, decodes)
        assertTrue(sweep.systemStopped)
        assertEquals(listOf("tap.ogg"), told)
    }

    private companion object {
        const val MODEL = "small-q5_1"
        const val PATH = "/models/small.bin"
    }
}
