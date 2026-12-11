/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.PassCheckpoint.Pass
import com.baba.callvault.transcription.PassCheckpoint.Plan
import com.baba.callvault.transcription.cloud.CloudError
import com.baba.callvault.transcription.cloud.CloudSeam
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 C `PassCheckpointTest`: every §4.4 row (parts round-trip; exact on-device start; cloud ±2,000 ms; index ≥ plan size;
 * a segment out of range; a VAD model change and a versionCode change make a new key; unreadable size → no checkpoint; two
 * writers → unique temps; cascade directory deletion; a rename deleting the old directory is CheckpointRenameTest), plus r2 M4 / L3: a sequential
 * run's `plannedFromMs = k × PASS_MS − overlap`; no plan-size discard when the estimated count grows; the last pass's
 * segment-range end; a cloud REJECTED at pass 3 keeps the checkpoint.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PassCheckpointTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val min = 60_000L
    private val plan20 = ChunkPlan.plan(20 * min)
    private val cloudPlan = ChunkPlan.plan(20 * min, overlapMs = CloudSeam.CLOUD_OVERLAP_MS)

    @Before
    fun setUp() = runBlocking {
        QueueTestKit.startWorkManager(workManagerRule)
        PassCheckpoint.root(context).deleteRecursively()
        PassCheckpoint.versionCode = { 20722 }
        PassCheckpoint.audioStamp = { _, _ -> "1000:5" }
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
    }

    @After
    fun tearDown() {
        PassCheckpoint.root(context).deleteRecursively()
        PassCheckpoint.versionCode = { com.baba.callvault.BuildConfig.VERSION_CODE }
        PassCheckpoint.audioStamp = defaultStamp
        EngineRuns.clearForTest()
        TranscriptionInFlight.releaseAll()
    }

    private val defaultStamp = PassCheckpoint.audioStamp

    private fun session(name: String = "a.ogg", key: String = "k", token: Long = 1L) = PassCheckpoint.open(context, name, key, token)!!

    private fun seg(start: Long, end: Long, text: String = "w", parts: List<TranscriptSegment> = emptyList()) =
        TranscriptSegment(start, end, text, parts)

    private fun seekablePass(i: Int, segments: List<TranscriptSegment> = listOf(seg(plan20[i].keepFromMs, plan20[i].keepFromMs + 1000))) =
        Pass(i, plan20[i].decodeFromMs, plan20[i].decodeFromMs, segments)

    private fun dirOf(name: String) = File(PassCheckpoint.root(context), PassCheckpoint.sha256(name))

    // ── Content ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun `a pass round-trips with its parts, the speaker seams`() {
        val parts = listOf(seg(1000, 2000, "שלום"), seg(2000, 3000, "מה נשמע"))
        session().write(Pass(0, 0, 0, listOf(seg(1000, 3000, "שלום מה נשמע", parts))))

        val back = session(token = 2).load(Plan.Seekable(plan20), cloud = false)

        assertEquals(parts, back.single().segments.single().parts)
    }

    @Test
    fun `the file name is a hash and no name is in the content outside the key`() {
        session(name = "Dana 0544557278.ogg", key = "name=Dana 0544557278.ogg").write(Pass(0, 0, 0, emptyList()))
        val file = dirOf("Dana 0544557278.ogg").listFiles()!!.single()
        assertFalse(file.name.contains("Dana") || file.parentFile!!.name.contains("Dana"))
    }

    // ── Validation ───────────────────────────────────────────────────────────────────────────

    @Test
    fun `the on-device start must match exactly, or the checkpoint is discarded and every pass is decoded again`() {
        session().apply { write(seekablePass(0)); write(seekablePass(1)) }
        val decoded = mutableListOf<Pair<Int, Boolean>>()
        val whispered = mutableListOf<Int>()
        val resume = PassResume(session(token = 2), plan20)

        resume.run(
            isInterrupted = { false },
            // Pass 2 now starts 20 ms later than the stored one: the file or the seek is not what it was.
            decode = { i, feed -> decoded += i to feed; PassResume.Slice(plan20[i].decodeFromMs + if (i == 1) 20 else 0, FloatArray(4)) },
            whisper = { _, chunk, i -> whispered += i; listOf(seg(chunk.keepFromMs, chunk.keepFromMs + 10)) },
        )

        assertEquals("nothing is stitched on a doubt: pass 1 is decoded again for whisper", listOf(0, 1, 2, 3), whispered)
        assertEquals(0, resume.resumed)
        assertEquals("the labeller heard each pass once", listOf(0, 1, 2, 3), decoded.filter { it.second }.map { it.first })
        // One slice on the heap (#63, r1 L6): the doubtful slice is dropped while 0 is decoded again, then decoded again itself.
        assertEquals(listOf(0 to true, 1 to true, 0 to false, 1 to false, 2 to true, 3 to true), decoded)
    }

    @Test
    fun `a cloud start may sit up to 2,000 ms before the planned one, never later and never further`() {
        // 📐 SEEK_SLOP_MS: an Opus packet is 20 ms and a 16 kHz AAC frame 64 ms (CloudUploadKit.packets cuts on 20 ms packets).
        fun loads(actualShift: Long): Boolean {
            PassCheckpoint.root(context).deleteRecursively()
            session().apply {
                write(Pass(0, 0, 0, emptyList()))
                write(Pass(1, cloudPlan[1].decodeFromMs, cloudPlan[1].decodeFromMs + actualShift, emptyList()))
            }
            return session(token = 2).load(Plan.Seekable(cloudPlan), cloud = true).size == 2
        }
        assertTrue(loads(0))
        assertTrue(loads(-2_000))
        assertFalse(loads(-2_001))
        assertFalse(loads(1))
    }

    @Test
    fun `an index at or past the seekable plan size discards`() {
        session().apply { write(seekablePass(0)); write(seekablePass(1)) }
        assertTrue(session(token = 2).load(Plan.Seekable(plan20.take(1)), cloud = false).isEmpty())
        assertFalse("discarded", dirOf("a.ogg").listFiles()!!.any { it.name.endsWith(".json") })
    }

    @Test
    fun `a segment outside its pass discards`() {
        session().write(seekablePass(0, listOf(seg(1000, plan20[0].endMs + PassCheckpoint.END_TOLERANCE_MS + 1))))
        assertTrue(session(token = 2).load(Plan.Seekable(plan20), cloud = false).isEmpty())
    }

    @Test
    fun `every pass end allows 250 ms and clamps to it, past that it discards`() {
        // Pass 1 of 4 (not the last): whisper stamped its last word 250 ms past the slice.
        session().apply { write(seekablePass(0, listOf(seg(1000, plan20[0].endMs + 250, "w", listOf(seg(1000, plan20[0].endMs + 250)))))) }
        val back = session(token = 2).load(Plan.Seekable(plan20), cloud = false)
        assertEquals(plan20[0].endMs, back.single().segments.single().endMs)
        assertEquals("parts clamped too", plan20[0].endMs, back.single().segments.single().parts.single().endMs)

        PassCheckpoint.root(context).deleteRecursively()
        session().write(seekablePass(0, listOf(seg(1000, plan20[0].endMs + 251))))
        assertTrue(session(token = 2).load(Plan.Seekable(plan20), cloud = false).isEmpty())
    }

    @Test
    fun `a delete wins over a run still writing, nothing is written under a deleted name`() {
        val running = session(name = "gone.ogg")
        running.write(Pass(0, 0, 0, emptyList()))

        PassCheckpoint.deleteFor(context, listOf("gone.ogg"))
        running.write(Pass(1, plan20[1].decodeFromMs, plan20[1].decodeFromMs, emptyList()))

        assertFalse(dirOf("gone.ogg").exists())
        session(name = "gone.ogg", token = 3).write(Pass(0, 0, 0, emptyList()))
        assertTrue("a run opened after the delete writes as usual", dirOf("gone.ogg").exists())
    }

    @Test
    fun `the last seekable pass ends at the audio length`() {
        val last = plan20.lastIndex
        session().apply {
            (0 until last).forEach { write(seekablePass(it)) }
            write(seekablePass(last, listOf(seg(plan20[last].keepFromMs, 20 * min))))
        }
        assertEquals(plan20.size, session(token = 2).load(Plan.Seekable(plan20), cloud = false).size)
        PassCheckpoint.root(context).deleteRecursively()
        session().apply {
            (0 until last).forEach { write(seekablePass(it)) }
            write(seekablePass(last, listOf(seg(plan20[last].keepFromMs, 20 * min + 251))))
        }
        assertTrue(session(token = 2).load(Plan.Seekable(plan20), cloud = false).isEmpty())
    }

    @Test
    fun `a sequential run plans k x PASS_MS minus the overlap, with no plan size, and its last pass ends at planned + pass + overlap`() {
        val o = CloudSeam.CLOUD_OVERLAP_MS
        val p = ChunkPlan.TARGET_CHUNK_MS
        val plan = Plan.Sequential(p, o)
        assertEquals(listOf(0L, p - o, 2 * p - o, 3 * p - o), (0..3).map(plan::plannedFromMs))

        // Six passes where an estimate once said four: no plan-size discard (the count can grow, r2 M4).
        session().apply { (0 until 6).forEach { write(Pass(it, plan.plannedFromMs(it), plan.plannedFromMs(it), emptyList())) } }
        assertEquals(6, session(token = 2).load(plan, cloud = true).size)

        assertEquals("the last stored pass may hold a minimum tail", 5 * p - o + p + o + ChunkPlan.MIN_TAIL_MS, plan.passEndMs(5, isLast = true))
        assertEquals(6 * p, plan.passEndMs(5, isLast = false))
    }

    @Test
    fun `a planned start that is not the plan's, a gap or a duplicate discards`() {
        session().apply { write(seekablePass(0)); write(Pass(1, plan20[1].decodeFromMs + 1, plan20[1].decodeFromMs + 1, emptyList())) }
        assertTrue(session(token = 2).load(Plan.Seekable(plan20), cloud = false).isEmpty())
        val file = File(dirOf("a.ogg"), PassCheckpoint.sha256("k") + ".json")
        file.writeText("""{"schema":1,"key":"k","passes":[{"index":0,"plannedFromMs":0,"actualFromMs":0,"segments":[]},{"index":2,"plannedFromMs":0,"actualFromMs":0,"segments":[]}]}""")
        assertTrue(session(token = 2).load(Plan.Seekable(plan20), cloud = false).isEmpty())
        file.parentFile!!.mkdirs()
        file.writeText("not json")
        assertTrue(session(token = 3).load(Plan.Seekable(plan20), cloud = false).isEmpty())
    }

    // ── Keys ─────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `a VAD model change and a versionCode change make a new key, and an unreadable size makes none`() {
        val dir = File(context.cacheDir, "models").apply { mkdirs() }
        val model = File(dir, "ggml-small.bin").apply { writeBytes(ByteArray(10)) }
        val vad = File(dir, "silero-v5.bin").apply { writeBytes(ByteArray(3)) }
        fun key() = PassCheckpoint.onDeviceKey(context, "a.ogg", Uri.parse("content://x/a.ogg"), model.path, vad.path, "he", "Dana", DecodeSettings.DEFAULT, PassCheckpoint.seekablePlan(20 * min))

        val first = key()!!
        val sequential = PassCheckpoint.onDeviceKey(context, "a.ogg", Uri.parse("content://x/a.ogg"), model.path, vad.path, "he", "Dana", DecodeSettings.DEFAULT, PassCheckpoint.SEQUENTIAL_PLAN)!!
        assertTrue("a walk's key names its plan (§4.4)", sequential.contains("plan:sequential"))
        assertNotEquals(first, sequential)
        vad.writeBytes(ByteArray(4))
        assertNotEquals("a VAD model change", first, key())
        val second = key()
        PassCheckpoint.versionCode = { 20723 }
        assertNotEquals("a versionCode change", second, key())

        PassCheckpoint.audioStamp = { _, _ -> null }
        assertNull("unreadable size: no key", key())
        assertNull("so no checkpoint", PassCheckpoint.open(context, "a.ogg", key(), 1L))
    }

    // ── Writers ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun `two writers use their own temps, so neither overwrites the other's half-written file`() {
        val dir = dirOf("a.ogg").apply { mkdirs() }
        val sha = PassCheckpoint.sha256("k")
        // Writer #7 died mid-write: its temp is there.
        val leftover = File(dir, "$sha.7.tmp").apply { writeText("half") }

        session(token = 8).write(Pass(0, 0, 0, emptyList()))

        assertEquals("half", leftover.readText())
        assertEquals(1, session(token = 9).load(Plan.Seekable(plan20), cloud = false).size)
    }

    @Test
    fun `the app-start prune drops week-old files and stale temps only`() {
        session().write(Pass(0, 0, 0, emptyList()))
        val dir = dirOf("a.ogg")
        val fresh = dir.listFiles()!!.single()
        val old = File(dir, "old.json").apply { writeText("{}"); setLastModified(System.currentTimeMillis() - PassCheckpoint.MAX_AGE_MS - 1000) }
        val temp = File(dir, "x.1.tmp").apply { writeText("{}"); setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000) }

        PassCheckpoint.prune(context)

        assertTrue(fresh.exists())
        assertFalse(old.exists())
        assertFalse(temp.exists())
    }

    // ── Deletion ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the cascade deletes the recording's directory`() = runBlocking {
        session(name = "gone.ogg").write(Pass(0, 0, 0, emptyList()))
        session(name = "kept.ogg").write(Pass(0, 0, 0, emptyList()))

        TranscriptCascade.deleteFor(context, listOf("gone.ogg"), CascadeReason.USER_DELETE)

        assertFalse(dirOf("gone.ogg").exists())
        assertTrue(dirOf("kept.ogg").exists())
    }

    // ── The runner's delete and keep rows ────────────────────────────────────────────────────

    private suspend fun catalogued(name: String) = RecordingCatalog.recordLocal(context, name, "content://local/$name".toUri(), 10L, 100L, RecordingOrigin.RECORDED)

    private fun runner(transcriber: Transcriber) =
        TranscriptionRunner(context, audioDurationMs = { 60_000L }, onFinished = { _, _ -> }, transcriber = transcriber)

    @Test
    fun `DONE deletes the checkpoint, a yield and a system stop keep it`() = runBlocking {
        listOf("done.ogg", "yield.ogg", "sys.ogg").forEach { catalogued(it); session(name = it).write(Pass(0, 0, 0, emptyList())) }

        runner { _, _, _, _, _, _, _ -> listOf(TranscriptSegment(0, 1000, "שלום")) }.runBatch(MODEL, PATH, "he", listOf("done.ogg"))
        runner { _, _, _, _, _, _, _ -> RunToken.required().interrupt(Interrupt.Yield(YieldReason.CALL)); emptyList() }
            .runBatch(MODEL, PATH, "he", listOf("yield.ogg"))
        runner { _, _, _, _, _, _, _ -> RunToken.required().interrupt(Interrupt.SystemStop("stopReason=6")); emptyList() }
            .runBatch(MODEL, PATH, "he", listOf("sys.ogg"))

        assertEquals(TranscriptState.DONE, TranscriptDatabase.get(context).transcriptDao().observe("done.ogg").first()!!.transcript.state)
        assertFalse(dirOf("done.ogg").exists())
        assertTrue(dirOf("yield.ogg").exists())
        assertTrue(dirOf("sys.ogg").exists())
    }

    @Test
    fun `a Stop and an on-device failure delete it, a cloud REJECTED at pass 3 keeps it`() = runBlocking {
        listOf("stop.ogg", "fail.ogg", "rejected.ogg").forEach { catalogued(it); session(name = it).write(Pass(0, 0, 0, emptyList())) }

        runner { _, _, _, _, _, _, _ -> RunToken.required().interrupt(Interrupt.UserStop); emptyList() }
            .runBatch(MODEL, PATH, "he", listOf("stop.ogg"))
        runner { _, _, _, _, _, _, _ -> throw IllegalStateException("whisper failed") }.runBatch(MODEL, PATH, "he", listOf("fail.ogg"))
        runner { _, _, _, _, _, _, _ -> throw CloudError(CloudError.Kind.REJECTED, "refused at pass 3", 400) }
            .runBatch("cloud:groq/whisper-large-v3", "", "he", listOf("rejected.ogg"))

        assertFalse(dirOf("stop.ogg").exists())
        assertFalse(dirOf("fail.ogg").exists())
        assertTrue("the retry tap must not re-upload passes 1 and 2 (r2 M6)", dirOf("rejected.ogg").exists())
    }

    private companion object {
        const val MODEL = "small-q5_1"
        const val PATH = "/models/small.bin"
    }
}
