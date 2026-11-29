/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1-G02 §4c, the stop-order test for the moved release: on the calling thread the stop takes the marks and the call's live
 * fields and marks the owner as releasing, THEN hands the release to the finish worker; the release, the levels and the turns
 * are taken inside that work; and the recorder-session owner is told before the work is queued. The service cannot be driven in a
 * unit test, so this reads its source and extracts the function by brace matching (never a fixed window).
 */
class StopOrderGuardTest {

    private val source: String = listOf(
        File("src/main/java/com/baba/callvault/services/recording/RecordingForegroundService.kt"),
        File("app/src/main/java/com/baba/callvault/services/recording/RecordingForegroundService.kt"),
    ).first { it.isFile }.readText()

    private fun functionBody(signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("$signature exists", start > 0)
        var depth = 0
        var i = source.indexOf('{', start)
        val open = i
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(open, i + 1)
            }
            i++
        }
        error("unbalanced braces after $signature")
    }

    @Test
    fun the_snapshot_comes_before_the_work_and_the_release_runs_inside_the_work() {
        val body = functionBody("private fun stopRecordingSessionAndService(")
        val marks = body.indexOf("PendingFlags.drain()")
        val snapshot = body.indexOf("val evidence = callEvidence.get()")
        val owner = body.indexOf("DaemonSessionOwnership.beginRelease(activeSession)")
        val work = body.indexOf("val finishCall")
        val release = body.indexOf("activeSession.release()")
        val levels = body.indexOf("CapturedCaptureLevels.take(")
        val turns = body.indexOf("CapturedSpeakerTurns.take(")
        val enqueue = body.indexOf("callFinishQueue.enqueue")
        assertTrue("every landmark is there", listOf(marks, snapshot, owner, work, release, levels, turns, enqueue).all { it > 0 })
        assertTrue("marks and the call's fields are taken before the work is made", marks < work && snapshot < work)
        assertTrue("the owner is told before the work is queued", owner < enqueue)
        assertTrue("the release runs inside the work, not before it", work < release)
        assertTrue("the levels and the turns are taken after the release, inside the work", release < levels && release < turns)
        assertTrue("the work is queued last", release < enqueue)
    }

    @Test
    fun the_capture_stopped_latch_is_opened_straight_after_the_release_even_when_it_throws() {
        val body = functionBody("private fun stopRecordingSessionAndService(")
        val release = body.indexOf("activeSession.release()")
        val marked = body.indexOf("job?.markCaptureStopped()")
        assertTrue(release in 1 until marked)
        assertTrue("it sits in a finally", body.substring(release, marked).contains("finally"))
    }

    @Test
    fun a_new_start_waits_for_the_last_capture_before_it_opens_its_own_and_destroy_stops_inline() {
        val start = functionBody("private fun startNewRecordingSession(")
        assertTrue(start.indexOf("awaitLastCaptureStopped()") in 0 until start.indexOf("newEngine()"))
        assertTrue(source.contains("stopRecordingSessionAndService(inline = true)"))
    }
}
