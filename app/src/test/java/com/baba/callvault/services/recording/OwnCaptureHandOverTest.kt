/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.OwnCaptureHandOver.Result
import com.baba.callvault.services.recording.handoff.HandoffReceiver
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.system.storage.OrphanStop
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StagingNote
import io.mockk.mockk
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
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

/** The hand-over works on the stopped session's own file, found through the real receiver, never through the session record. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnCaptureHandOverTest {

    private val startedAt = 1_000_000L
    private fun stagedFile(withNote: Boolean = true): File = File.createTempFile("callvault_staged", ".webm").also {
        it.deleteOnExit()
        if (withNote) SafHelper.writeStagingNote(it, "content://tree/f", "call.webm", "audio/webm", nowMs = startedAt)
    }

    private class Env : OwnCaptureHandOver.Env {
        val lines = mutableListOf<String>()
        val events = mutableListOf<String>()
        var laterCall: Boolean? = false
        var liveAtSchedule: Boolean? = null
        override fun callLoggedAfter(sinceMillis: Long): Boolean? = laterCall
        override fun callEndedAt(): Long? = 1_060_000L
        override fun now(): Long = 1_400_000L
        override fun scheduleRescueNow(file: File) { liveAtSchedule = LiveStagingFiles.isLive(file); events += "rescueNow" }
        override fun scheduleRescue() { events += "quietRescue" }
        override fun finishWaiting(file: File, name: String, mimeType: String): Boolean { events += "waitingFinish"; return true }
        override fun record(line: String) { lines += line }
        val catalogued = mutableListOf<OwnCaptureHandOver.DirectOutput>()
        var catalogueResult = true
        override fun catalogueDirect(output: OwnCaptureHandOver.DirectOutput): Boolean { catalogued += output; return catalogueResult }
    }

    @Before fun clean() { LiveStagingFiles.clearForTest(); HandoffReceiver.setHeldForTest(null, 0, false) }
    @After fun clean2() { LiveStagingFiles.clearForTest(); HandoffReceiver.setHeldForTest(null, 0, false) }

    private fun noteOf(f: File) = StagingNote.decode(StagingNote.fileFor(f).readText())!!

    /** The real path: a session begins with its staging file, is stale, and the heal's stop returns that file. */
    private fun stopStaleSessionOf(file: File?, direct: HandoffReceiver.DirectOutput? = null): HandoffReceiver.LeftoverResult {
        HandoffReceiver.begin(
            HandoffReceiver.Target(FileDescriptor(), "audio/webm", 0, 32_000, true),
            stagingFile = file,
            direct = direct,
        )
        HandoffReceiver.setHeldForTest(mockk(relaxed = true), sinceMs = 1_000, live = true, keepSession = true)
        return HandoffReceiver.releaseLeftover(callActive = false, nowMs = 96_000, stopJoinMs = 50, stopGraceMs = 50)
    }

    @Test
    fun a_handoff_sessions_file_stopped_by_the_heal_is_marked_and_rescued_as_saved_in_full() {
        val file = stagedFile()
        val out = stopStaleSessionOf(file)
        assertEquals("the stopped session's own file comes back", file, out.file)
        val env = Env()
        assertEquals(Result.SAVED_IN_FULL, OwnCaptureHandOver.handOver(env, out.file, null))
        assertEquals(OrphanStop.CALL_ENDED, noteOf(file).orphanStop)
        assertEquals(listOf("rescueNow", "quietRescue"), env.events)
        assertTrue(env.lines.toString(), env.lines.any { it.contains("own capture stopped; its file was handed to the rescue as saved in full") })
    }

    @Test
    fun an_unrelated_session_record_and_its_file_are_never_read_marked_or_cleared() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val other = stagedFile()
        OrphanRecorderSession.noteSessionStarted(context, other)
        val file = stagedFile()
        val out = stopStaleSessionOf(file)
        OwnCaptureHandOver.handOver(Env(), out.file, null)
        assertEquals("the record still names the other session's file", other.absolutePath, OrphanRecorderSession.sessionStagingPath(context))
        assertEquals("and that file's note is untouched", OrphanStop.NONE, noteOf(other).orphanStop)
        assertEquals(OrphanStop.CALL_ENDED, noteOf(file).orphanStop)
    }

    @Test
    fun a_session_with_no_known_file_marks_nothing_and_says_so() {
        val env = Env()
        val out = stopStaleSessionOf(null)
        assertNull(out.file)
        assertEquals(Result.NO_FILE, OwnCaptureHandOver.handOver(env, out.file, null))
        assertEquals(emptyList<String>(), env.events)
        assertTrue(env.lines.toString(), env.lines.any { it.contains("no session file") })
    }

    @Test
    fun a_file_with_no_note_is_left_alone_and_logged_never_left_to_be_called_cut_off() {
        val file = stagedFile(withNote = false)
        val env = Env()
        assertEquals(Result.MARK_FAILED, OwnCaptureHandOver.handOver(env, file, null))
        assertEquals(emptyList<String>(), env.events)
        assertTrue(env.lines.toString(), env.lines.any { it.contains("no readable note") && it.contains("left alone") })
    }

    @Test
    fun a_file_in_waiting_storage_is_finished_there_not_sent_to_the_cut_off_rescue() {
        val dir = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "waiting").apply { mkdirs() }
        val waiting = File.createTempFile("rec_wait_", ".tmp", dir).also { it.writeBytes(ByteArray(2000)) }
        SafHelper.writeStagingNote(waiting, "none", "call.webm", "audio/webm", nowMs = startedAt)
        val env = Env()
        assertEquals(Result.WAITING_KEPT, OwnCaptureHandOver.handOver(env, waiting, null))
        assertEquals(listOf("waitingFinish"), env.events)
    }

    @Test
    fun a_later_call_in_the_log_or_an_unreadable_log_means_not_saved_in_full() {
        for (later in listOf(true, null)) {
            val file = stagedFile()
            val env = Env().apply { laterCall = later }
            assertEquals(Result.STOPPED_NOT_FULL, OwnCaptureHandOver.handOver(env, file, null))
            assertEquals(OrphanStop.STOPPED, noteOf(file).orphanStop)
            assertTrue(env.lines.toString(), env.lines.any { it.contains("not saved in full") })
        }
    }

    @Test
    fun a_late_encoder_keeps_the_file_registered_live_until_it_ends_then_the_rescue_is_queued() {
        val file = stagedFile()
        val env = Env()
        val go = CountDownLatch(1)
        val encoder = Thread { go.await() }.apply { start() }
        val worker = Thread { OwnCaptureHandOver.handOver(env, file, encoder, waitMs = 10_000) }.apply { start() }
        Thread.sleep(200)
        assertTrue("registered live while the encoder writes", LiveStagingFiles.isLive(file))
        assertFalse(env.events.contains("rescueNow"))
        go.countDown()
        worker.join(5_000)
        assertFalse(LiveStagingFiles.isLive(file))
        assertEquals(false, env.liveAtSchedule)
        assertTrue(env.events.contains("rescueNow"))
    }

    @Test
    fun an_encoder_that_outlives_the_bound_does_not_pin_the_file_live_forever() {
        val file = stagedFile()
        val env = Env()
        val never = CountDownLatch(1)
        val encoder = Thread { never.await() }.apply { isDaemon = true; start() }
        OwnCaptureHandOver.handOver(env, file, encoder, waitMs = 100)
        assertFalse(LiveStagingFiles.isLive(file))
        assertTrue(env.lines.toString(), env.lines.any { it.contains("still writing") })
        never.countDown()
    }

    private val directOutput = HandoffReceiver.DirectOutput(android.net.Uri.parse("content://tree/f/call.webm"), "call.webm", startedAt)

    @Test
    fun a_session_written_straight_into_the_folder_is_catalogued_from_the_receivers_own_record() {
        val env = Env()
        val out = stopStaleSessionOf(null, directOutput)
        assertNull(out.file)
        assertEquals("the receiver hands back the session's own direct output", directOutput, out.direct)
        assertEquals(Result.CATALOGUED_DIRECT, OwnCaptureHandOver.handOver(env, out.file, null, direct = out.direct))
        assertEquals(listOf(directOutput), env.catalogued)
        assertTrue(env.lines.toString(), env.lines.any { it.contains("queued to be added to the library (ok=true)") })
    }

    @Test
    fun a_direct_file_whose_library_write_failed_is_reported_not_deleted_and_not_called_done() {
        val env = Env().also { it.catalogueResult = false }
        val out = stopStaleSessionOf(null, directOutput)
        assertEquals(Result.CATALOGUED_DIRECT, OwnCaptureHandOver.handOver(env, out.file, null, direct = out.direct))
        assertTrue(env.lines.toString(), env.lines.any { it.contains("(ok=false)") })
    }

    @Test
    fun a_staged_session_never_reads_another_sessions_direct_output() {
        val env = Env()
        stopStaleSessionOf(null, directOutput)
        HandoffReceiver.setHeldForTest(null, 0, false)
        val out = stopStaleSessionOf(stagedFile())
        assertNull("the new session began without a direct output", out.direct)
        OwnCaptureHandOver.handOver(env, out.file, null, direct = out.direct)
        assertEquals(emptyList<OwnCaptureHandOver.DirectOutput>(), env.catalogued)
    }

    @Test
    fun a_file_marked_for_the_rescue_is_rescue_owned_and_an_unmarked_or_unreadable_one_is_not() {
        val marked = stagedFile()
        assertFalse(StagingNote.isRescueOwned(marked))
        StagingNote.markOrphanStop(marked, OrphanStop.CALL_ENDED, 10, durable = false)
        assertTrue(StagingNote.isRescueOwned(marked))
        assertFalse("no note is not rescue-owned", StagingNote.isRescueOwned(stagedFile(withNote = false)))
        val broken = stagedFile(withNote = false)
        StagingNote.fileFor(broken).writeText("not a note")
        assertFalse("an unreadable note is not rescue-owned", StagingNote.isRescueOwned(broken))
    }
}
