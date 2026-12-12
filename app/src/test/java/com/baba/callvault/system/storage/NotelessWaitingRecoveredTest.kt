/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.SafeLine
import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneId

/** G16 §2.3 T1 rows 1-11 (N2-046 second half): a waiting file with no readable note is recovered, never left for ever. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotelessWaitingRecoveredTest {

    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private val quiet = CutOffRescuePolicy.QUIET_MS
    private lateinit var waitingDir: File
    private lateinit var stagingDir: File

    @Before fun setUp() {
        waitingDir = tmp.newFolder("waiting"); stagingDir = tmp.newFolder("staging")
        LiveStagingFiles.clearForTest(); com.baba.callvault.services.recording.PlayableFile.checkForTest = { true }
    }
    @After fun tearDown() {
        LiveStagingFiles.clearForTest(); com.baba.callvault.services.recording.PlayableFile.checkForTest = null; StagingNote.renameForTest = null
    }

    private val ogg = "OggS".toByteArray() + ByteArray(400)

    private inner class Env(override val files: List<File>) : WaitingPublisher.Env {
        override val now = this@NotelessWaitingRecoveredTest.now
        override val stagingDir: File? get() = this@NotelessWaitingRecoveredTest.stagingDir
        override val zone: ZoneId get() = ZoneId.of("UTC")
        val lines = ArrayList<String>()
        val published = ArrayList<String>()
        val queued = ArrayList<File>()
        override fun folderProblem(): String? = null
        override fun callActive() = false
        override fun publish(file: File, name: String, mimeType: String): Pair<Uri, String> { published += name; return "content://x/$name".toUri() to name }
        override suspend fun beforeCatalog(name: String, uri: Uri, mimeType: String, note: WaitingNote) = false
        override suspend fun catalog(name: String, uri: Uri, bytes: Long, startedAt: Long): Throwable? = null
        override suspend fun afterSaved(saved: SavedCallSteps.Saved) {}
        override fun enqueueRepair(file: File): String? { queued += file; return "pending" }
        override fun record(line: SafeLine) { lines += line.render() }
    }

    private fun noteless(bytes: ByteArray = ogg, name: String = "rec_wait_1.tmp", ageMs: Long = quiet + 1): File =
        File(waitingDir, name).apply { writeBytes(bytes); setLastModified(now - ageMs) }

    private fun run(vararg files: File): Env = Env(files.toList()).also { runBlocking { WaitingPublisher.run(it) } }

    // ---- the policy rows ----------------------------------------------------------------------------------------

    @Test
    fun `T1 rows as a table`() {
        fun d(hasNote: Boolean, size: Long?, finished: Boolean = false, age: Long = quiet + 1, call: Boolean = false, live: Boolean = false, tmpNote: Boolean = false, staging: Boolean = false) =
            WaitingPolicy.publishDecision(hasNote, size, finished, age, call, live, tmpNote, staging)
        assertEquals("1", WaitingPolicy.Publish.WAIT, d(true, 4_096, finished = true, live = true))
        assertEquals("2", WaitingPolicy.Publish.WAIT, d(false, 4_096, age = 1))
        assertEquals("2 call", WaitingPolicy.Publish.WAIT, d(false, 4_096, call = true))
        assertEquals("3", WaitingPolicy.Publish.DISCARD_EMPTY, d(true, 0))
        assertEquals("4", WaitingPolicy.Publish.NOW, d(true, 4_096, finished = true))
        assertEquals("5", WaitingPolicy.Publish.NOW, d(true, 4_096))
        assertEquals("6", WaitingPolicy.Publish.DISCARD_EMPTY, d(false, 0))
        assertEquals("7", WaitingPolicy.Publish.RECOVER_FROM_TMP, d(false, 4_096, tmpNote = true, staging = true))
        assertEquals("8", WaitingPolicy.Publish.RECOVER_FROM_STAGING_NOTE, d(false, 4_096, staging = true))
        assertEquals("9", WaitingPolicy.Publish.RECOVER_FROM_FILE, d(false, 4_096))
        assertEquals("11", WaitingPolicy.Publish.WAIT, d(true, null, finished = true))
    }

    // ---- through the publisher ----------------------------------------------------------------------------------

    @Test
    fun `row 6 - noteless and empty is discarded, logged`() {
        val f = noteless(ByteArray(0))
        val env = run(f)
        assertFalse(f.exists())
        assertTrue(env.lines.any { it.contains("holds no audio") })
    }

    @Test
    fun `row 7 - a note temp that decodes is used, its name passed through freeName`() {
        val other = File(waitingDir, "rec_wait_0.tmp").apply { writeBytes(ogg); setLastModified(now) }
        WaitingNote.write(other, WaitingNote(StagingNote("none", "a.ogg", "audio/ogg", now), null), durable = true)
        val f = noteless()
        File(StagingNote.fileFor(f).path + StagingNote.TMP_SUFFIX).writeText(WaitingNote(StagingNote("none", "a.ogg", "audio/ogg", 5L), null).encode())
        val env = run(f, other)
        assertEquals("a (1).ogg", WaitingNote.read(f)!!.note.fileName)
        assertTrue(f.exists())
        assertTrue(env.lines.any { it.startsWith("waiting: recovered a recording with no note:") && it.contains("from=tmp") })
    }

    @Test
    fun `row 8 - an orphaned staging note linked by movedTo is used before synthesis, and removed after the write`() {
        val f = noteless()
        val orphan = File(stagingDir, "rec_stage_9.tmp.note")
        orphan.writeText(StagingNote("content://f", "real-name.ogg", "audio/ogg", 7L, extra = mapOf(WaitingRecovery.KEY_MOVED_TO to f.name)).encode())
        val env = run(f)
        assertEquals("real-name.ogg", WaitingNote.read(f)!!.note.fileName)
        assertFalse(orphan.exists())
        assertTrue(env.lines.any { it.contains("from=staging") })
    }

    @Test
    fun `row 8 - an unlinked staging note is used only when it is the one candidate`() {
        val a = noteless(name = "rec_wait_a.tmp")
        val b = noteless(name = "rec_wait_b.tmp")
        File(stagingDir, "rec_stage_9.tmp.note").writeText(StagingNote("content://f", "real.ogg", "audio/ogg", 7L).encode())
        run(a, b)
        assertTrue("two noteless files: ambiguous, synthesized", WaitingNote.read(a)!!.note.fileName.startsWith(WaitingRecovery.RECOVERED_PREFIX))
    }

    @Test
    fun `row 9 - a synthesized note from the mtime and the magic bytes, started_from=mtime`() {
        val f = noteless()
        val env = run(f)
        val note = WaitingNote.read(f)!!
        assertTrue(note.note.fileName, note.note.fileName.matches(Regex("""CallVault_recovered_\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}\.ogg""")))
        assertEquals("audio/ogg", note.note.mimeType)
        assertEquals(WaitingRecovery.STARTED_FROM_MTIME, note.note.extra[WaitingRecovery.KEY_STARTED_FROM])
        assertTrue(env.lines.any { it.contains("fmt=ogg from=file") })
        assertFalse("no raw name in the line", env.lines.any { it.contains("rec_wait_1") })
    }

    @Test
    fun `row 9 - an mp4 by its ftyp box, unknown bytes to bin and later to G02-E's queue, never deleted`() {
        val mp4 = noteless(byteArrayOf(0, 0, 0, 24) + "ftypM4A ".toByteArray() + ByteArray(300), name = "rec_wait_m.tmp")
        val raw = noteless(ByteArray(300) { 5 }, name = "rec_wait_r.tmp")
        run(mp4, raw)
        assertTrue(WaitingNote.read(mp4)!!.note.fileName.endsWith(".m4a"))
        assertTrue(WaitingNote.read(raw)!!.note.fileName.endsWith(".bin"))
        com.baba.callvault.services.recording.PlayableFile.checkForTest = { false }
        val env = run(raw)
        assertEquals(listOf(raw), env.queued)
        assertTrue(raw.exists())
    }

    @Test
    fun `row 10 - a recovery write that fails leaves it, one line per file per process`() {
        val f = noteless(name = "rec_wait_fail.tmp")
        StagingNote.renameForTest = { _, _ -> false }
        val first = run(f)
        val second = run(f)
        assertTrue(f.exists())
        assertEquals(1, first.lines.count { it.contains("could not write a recovered note") })
        assertEquals(0, second.lines.count { it.contains("could not write a recovered note") })
    }

    @Test
    fun `after recovery the next pass publishes it`() {
        val f = noteless()
        run(f)
        val env = run(f)
        assertEquals(1, env.published.size)
        assertNotNull(env.published.single())
    }
}
