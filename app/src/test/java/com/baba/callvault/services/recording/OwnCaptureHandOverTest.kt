/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.OwnCaptureHandOver.Result
import com.baba.callvault.system.storage.LiveStagingFiles
import java.io.File
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OwnCaptureHandOverTest {

    private val file = File.createTempFile("staged", ".webm").also { it.deleteOnExit() }

    private class Env(val file: File?) : OrphanRecorderSession.Environment {
        val lines = mutableListOf<String>()
        val events = mutableListOf<String>()
        var startedAt: Long? = 1_000_000L
        var laterCall: Boolean? = false
        var appCall = false
        var markOk = true
        var liveDuringSchedule: Boolean? = null
        override fun ownedHere() = false
        override fun callInProgress(): Boolean? = false
        override fun orphanStartedAt(exclude: File?): Long? = startedAt
        override fun lastNoCallAt() = 0L
        override fun liveCallBeganAt(): Long? = null
        override fun markNoCall() {}
        override fun markNoSession() {}
        override fun clearSessionRecord(keep: File?) { events += "clear" }
        override fun scheduleRescue() { events += "quietRescue" }
        override fun orphanStagingFile(exclude: File?): File? = file
        override fun markOrphanStopped(file: File, callEnded: Boolean, ranOnSeconds: Int, appCall: Boolean): Boolean {
            events += "mark(full=$callEnded)"; return markOk
        }
        override fun callEndedAt(): Long? = 1_060_000L
        override fun now(): Long = 1_400_000L
        override fun scheduleRescueNow(file: File) { liveDuringSchedule = LiveStagingFiles.isLive(file); events += "rescueNow" }
        override fun callLoggedAfter(sinceMillis: Long): Boolean? = laterCall
        override fun orphanWasAppCall() = appCall
        override fun record(line: String) { lines += line }
    }

    @Before fun clean() = LiveStagingFiles.clearForTest()
    @After fun clean2() = LiveStagingFiles.clearForTest()

    @Test
    fun a_finished_file_is_marked_saved_in_full_and_handed_to_the_instant_rescue() {
        val env = Env(file)
        assertEquals(Result.SAVED_IN_FULL, OwnCaptureHandOver.handOver(env, null))
        assertEquals(listOf("mark(full=true)", "rescueNow", "clear", "quietRescue"), env.events)
        assertTrue(env.lines.toString(), env.lines.any { it.contains("own capture stopped; its file was handed to the rescue as saved in full") })
    }

    @Test
    fun a_late_encoder_keeps_the_file_registered_live_until_it_ends_then_the_rescue_is_queued() {
        val env = Env(file)
        val go = CountDownLatch(1)
        val encoder = Thread { go.await() }.apply { start() }
        val worker = Thread { OwnCaptureHandOver.handOver(env, encoder, waitMs = 10_000) }.apply { start() }
        Thread.sleep(200)
        assertTrue("registered live while the encoder writes", LiveStagingFiles.isLive(file))
        assertFalse("nothing queued yet", env.events.contains("rescueNow"))
        go.countDown()
        worker.join(5_000)
        assertFalse("released once it ended", LiveStagingFiles.isLive(file))
        assertEquals(false, env.liveDuringSchedule)
        assertTrue(env.events.contains("rescueNow"))
    }

    @Test
    fun an_encoder_that_outlives_the_bound_does_not_pin_the_file_live_forever() {
        val env = Env(file)
        val never = CountDownLatch(1)
        val encoder = Thread { never.await() }.apply { isDaemon = true; start() }
        OwnCaptureHandOver.handOver(env, encoder, waitMs = 100)
        assertFalse(LiveStagingFiles.isLive(file))
        assertTrue(env.lines.toString(), env.lines.any { it.contains("still writing") })
        never.countDown()
    }

    @Test
    fun a_later_call_in_the_log_or_an_unreadable_log_means_not_saved_in_full() {
        for (later in listOf(true, null)) {
            val env = Env(file).apply { laterCall = later }
            assertEquals(Result.STOPPED_NOT_FULL, OwnCaptureHandOver.handOver(env, null))
            assertTrue(env.events.contains("mark(full=false)"))
            assertTrue(env.lines.toString(), env.lines.any { it.contains("not saved in full") })
        }
    }

    @Test
    fun an_app_call_with_an_unreadable_call_log_is_still_saved_in_full() {
        val env = Env(file).apply { laterCall = null; appCall = true }
        assertEquals(Result.SAVED_IN_FULL, OwnCaptureHandOver.handOver(env, null))
    }

    @Test
    fun no_session_file_leaves_it_to_the_quiet_wait_rescue() {
        val env = Env(null)
        assertEquals(Result.NO_FILE, OwnCaptureHandOver.handOver(env, null))
        assertEquals(listOf("quietRescue"), env.events)
    }

    @Test
    fun a_file_that_cannot_be_marked_is_left_to_the_quiet_wait_rescue_and_said_so() {
        val env = Env(file).apply { markOk = false }
        assertEquals(Result.MARK_FAILED, OwnCaptureHandOver.handOver(env, null))
        assertFalse(env.events.contains("rescueNow"))
        assertTrue(env.events.contains("quietRescue"))
        assertTrue(env.lines.toString(), env.lines.any { it.contains("could not mark") })
    }
}
