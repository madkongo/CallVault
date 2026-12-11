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
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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

/** G10 §2.5 / §11 RunnerInterruptTest: the runner decides from the token alone (H3, H5), through the real runner and Room. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RunnerInterruptTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = TranscriptDatabase.get(context).transcriptDao()

    @Before
    fun setUp() = runBlocking {
        FakeNativeAbort.install()
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
    }

    @After fun tearDown() { EngineRuns.clearForTest() }

    private suspend fun catalogued(name: String) =
        RecordingCatalog.recordLocal(context, name, "content://local/$name".toUri(), 10L, 100L, origin = RecordingOrigin.RECORDED)

    private suspend fun stored(name: String) = dao.observe(name).first()

    private fun runner(audioMs: Long = 60_000L, transcriber: Transcriber) =
        TranscriptionRunner(context, audioDurationMs = { audioMs }, onFinished = { _, _ -> }, transcriber = transcriber)

    private suspend fun redoOf(name: String) {
        dao.upsertTranscript(TranscriptEntry(name, TranscriptState.DONE, "small-q5_1", "he", 5L))
        dao.replaceSegments(name, listOf(TranscriptSegmentEntry(displayName = name, startMs = 0, endMs = 1, text = "old words")))
        TranscribeAgainBackup.save(context, dao.findTranscript(name)!!)
        dao.upsertTranscript(TranscriptEntry(name, TranscriptState.QUEUED, updatedAt = 6L))
    }

    @Test
    fun `a yield during the wrong-script fallback stores nothing and leaves the row queued`() = runBlocking {
        catalogued("y.ogg")
        var calls = 0
        val r = runner { _, _, _, _, _, _, _ ->
            calls++
            if (calls == 1) listOf(TranscriptSegment(0, 1000, "this came back in English, not Hebrew at all"))
            else { RunToken.required().interrupt(Interrupt.Yield(YieldReason.CALL)); listOf(TranscriptSegment(0, 1000, "חלקי")) }
        }

        r.runBatch(MODEL, PATH, "he", listOf("y.ogg"))

        val row = stored("y.ogg")!!
        assertEquals(TranscriptState.QUEUED, row.transcript.state)
        assertTrue("a yielded run stored words", row.segments.isEmpty())
        assertTrue(r.systemStopped)
    }

    @Test
    fun `a yield mid-pass that surfaces as a failed pass is never FAILED`() = runBlocking {
        catalogued("p.ogg")
        val r = runner { _, _, _, _, _, _, _ ->
            RunToken.required().interrupt(Interrupt.Yield(YieldReason.HOT))
            throw WhisperResult.PassFailedException(-6, "whisper failed on pass 2/4 (code -6)")
        }

        r.runBatch(MODEL, PATH, "he", listOf("p.ogg"))

        assertEquals(TranscriptState.QUEUED, stored("p.ogg")!!.transcript.state)
    }

    @Test
    fun `a partial list returned with the token yielded is never stored`() = runBlocking {
        catalogued("partial.ogg")
        val r = runner { _, _, _, _, _, _, _ ->
            RunToken.required().interrupt(Interrupt.Yield(YieldReason.SAVER))
            listOf(TranscriptSegment(0, 1000, "שלום רק ההתחלה"))
        }

        r.runBatch(MODEL, PATH, "he", listOf("partial.ogg"))

        val row = stored("partial.ogg")!!
        assertEquals(TranscriptState.QUEUED, row.transcript.state)
        assertTrue(row.segments.isEmpty())
    }

    @Test
    fun `a system stop leaves the row queued and a redo's backup untouched`() = runBlocking {
        catalogued("s.ogg")
        redoOf("s.ogg")
        val r = runner { _, _, _, _, _, _, _ ->
            RunToken.required().interrupt(Interrupt.SystemStop("stopReason=6"))
            emptyList()
        }

        r.runBatch(MODEL, PATH, "he", listOf("s.ogg"))

        assertEquals(TranscriptState.QUEUED, stored("s.ogg")!!.transcript.state)
        assertNotNull("the backup of the redo was spent by a system stop", TranscribeAgainBackup.peek(context, "s.ogg"))
        assertEquals(listOf("old words"), stored("s.ogg")!!.segments.map { it.text })
        assertTrue(r.systemStopped)
    }

    @Test
    fun `a system stop never re-creates a row the delete cascade removed during the run`() = runBlocking {
        catalogued("gone.ogg")
        val r = runner { _, _, _, _, _, _, _ ->
            dao.deleteFor("gone.ogg")
            RunToken.required().interrupt(Interrupt.SystemStop("stopReason=1"))
            emptyList()
        }

        r.runBatch(MODEL, PATH, "he", listOf("gone.ogg"))

        assertNull(stored("gone.ogg"))
    }

    @Test
    fun `the worker stopping with no token reason is a system stop, never a user Stop`() = runBlocking {
        catalogued("w.ogg")
        redoOf("w.ogg")
        val r = runner { _, _, _, _, _, _, _ -> error("decode cut short") }

        // isStopped turns true while the recording decodes (the batch reads it once before it starts the recording).
        var asked = 0
        r.runBatch(MODEL, PATH, "he", listOf("w.ogg"), shouldStop = { asked++ > 0 })

        assertEquals("a WorkManager stop was treated as a Stop button (H5)", TranscriptState.QUEUED, stored("w.ogg")!!.transcript.state)
        assertNotNull(TranscribeAgainBackup.peek(context, "w.ogg"))
    }

    @Test
    fun `a spurious native abort is resumable, never FAILED`() = runBlocking {
        catalogued("sp.ogg")
        val r = runner { _, _, _, _, _, _, _ ->
            RunToken.required().interrupt(Interrupt.SystemStop(EngineAbortCheck.SPURIOUS_ABORT))
            throw WhisperResult.PassFailedException(-6, "x")
        }

        r.runBatch(MODEL, PATH, "he", listOf("sp.ogg"))

        assertEquals(TranscriptState.QUEUED, stored("sp.ogg")!!.transcript.state)
        assertTrue(r.systemStopped)
    }

    @Test
    fun `a user Stop restores the redo's previous transcript`() = runBlocking {
        catalogued("u.ogg")
        redoOf("u.ogg")
        val r = runner { _, _, _, _, _, _, _ ->
            RunToken.required().interrupt(Interrupt.UserStop)
            listOf(TranscriptSegment(0, 1, "partial"))
        }

        r.runBatch(MODEL, PATH, "he", listOf("u.ogg"))

        val row = stored("u.ogg")!!
        assertEquals(TranscriptState.DONE, row.transcript.state)
        assertEquals(listOf("old words"), row.segments.map { it.text })
        assertFalse(r.systemStopped)
    }

    @Test
    fun `a delete during the decode stores nothing and never restores the backup`() = runBlocking {
        catalogued("d.ogg")
        redoOf("d.ogg")
        val r = runner { _, _, _, _, _, _, _ ->
            RunToken.required().interrupt(Interrupt.Delete(Interrupt.Delete.Scope.RECORDING))
            listOf(TranscriptSegment(0, 1, "שלום עולם"))
        }

        r.runBatch(MODEL, PATH, "he", listOf("d.ogg"))

        assertNull(stored("d.ogg"))
        assertNull(TranscribeAgainBackup.peek(context, "d.ogg"))
    }

    @Test
    fun `a delete during a fallback decode skips every later native call and stores nothing`() = runBlocking {
        catalogued("f.ogg")
        var calls = 0
        val r = runner { _, _, _, _, _, _, _ ->
            calls++
            if (calls == 1) listOf(TranscriptSegment(0, 1000, "this came back in English, not Hebrew at all"))
            // Still the wrong script, so WrongScriptRetry would go on to its next fallback: it must not reach native.
            else { RunToken.required().interrupt(Interrupt.Delete(Interrupt.Delete.Scope.RECORDING)); listOf(TranscriptSegment(0, 1000, "still English, still the wrong script")) }
        }

        r.runBatch(MODEL, PATH, "he", listOf("f.ogg"))

        assertEquals("a fallback ran after the delete", 2, calls)
        assertNull(stored("f.ogg"))
    }

    @Test
    fun `one recording's first decode and fallbacks hold one permit, so a summary cannot load between them`() = runBlocking {
        catalogued("perm.ogg")
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val summaryEntered = CompletableDeferred<Unit>()
        var calls = 0
        val r = runner { _, _, _, _, _, _, _ ->
            calls++
            events += "decode$calls"
            if (calls == 1) {
                kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                    HeavyModelPermit.withPermit(RunToken(RunKind.SUMMARY, "other.ogg", RunEngine.LLAMA)) { events += "summary" }
                    summaryEntered.complete(Unit)
                }
                kotlinx.coroutines.delay(100)
                listOf(TranscriptSegment(0, 1000, "this came back in English, not Hebrew at all"))
            } else {
                kotlinx.coroutines.delay(100)
                listOf(TranscriptSegment(0, 1000, "שלום עולם"))
            }
        }

        r.runBatch(MODEL, PATH, "he", listOf("perm.ogg"))
        summaryEntered.await()

        assertTrue(calls >= 2)
        assertEquals("the summary loaded between two decodes of one recording", "summary", events.last())
    }

    @Test
    fun `every run is registered while it runs and unregistered on every exit`() = runBlocking {
        catalogued("ok.ogg")
        catalogued("bad.ogg")
        var seenLive = 0
        val r = runner { _, uri, _, _, _, _, _ ->
            seenLive = EngineRuns.snapshot().size
            if (uri.toString().contains("bad")) error("cannot decode")
            listOf(TranscriptSegment(0, 1, "שלום"))
        }

        r.runBatch(MODEL, PATH, "he", listOf("ok.ogg", "bad.ogg"))

        assertEquals(1, seenLive)
        assertTrue("a token leaked after its run", EngineRuns.snapshot().isEmpty())
        assertFalse("the permit leaked after the run", HeavyModelPermit.isHeld)
    }

    private companion object {
        const val MODEL = "small-q5_1"
        const val PATH = "/models/small.bin"
    }
}
