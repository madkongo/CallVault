/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrayReleaseReportTest {

    private fun report(
        own: Set<Int> = setOf(7),
        after: List<RecordingConfigFact>? = emptyList(),
        before: List<RecordingConfigFact>? = listOf(RecordingConfigFact(2000, 4321, 7, 1)),
        released: List<ReleasedCapture> = listOf(ReleasedCapture("direct", 7, true, null)),
    ) = StrayReleaseReport(
        hostUid = 2000, hostPid = 4321, refusedBecause = null, ownSessionIds = own,
        released = released, scrcpyKilled = 0, before = before, after = after,
    )

    @Test
    fun nothing_left_after_the_release_but_the_op_runs_is_the_orphan() {
        assertEquals(StuckCause.ORPHAN, report(after = emptyList()).cause())
    }

    @Test
    fun a_capture_of_ours_still_listed_after_the_release_means_the_release_did_not_take() {
        assertEquals(StuckCause.OURS_STILL_LIVE, report(after = listOf(RecordingConfigFact(2000, 4321, 7, 1))).cause())
    }

    @Test
    fun a_capture_of_the_hosts_own_pid_with_no_handle_is_untracked() {
        assertEquals(StuckCause.OURS_UNTRACKED, report(after = listOf(RecordingConfigFact(2000, 4321, 99, 1))).cause())
    }

    @Test
    fun a_capture_of_another_shell_process_is_not_ours() {
        assertEquals(StuckCause.OTHER_SHELL, report(after = listOf(RecordingConfigFact(2000, 5555, 99, 1))).cause())
    }

    @Test
    fun another_shell_capture_with_no_visible_pid_is_still_not_ours() {
        assertEquals(StuckCause.OTHER_SHELL, report(after = listOf(RecordingConfigFact(2000, null, 99, 1))).cause())
    }

    @Test
    fun an_app_capture_of_another_uid_is_ignored_for_the_cause() {
        assertEquals(StuckCause.ORPHAN, report(after = listOf(RecordingConfigFact(10123, 999, 50, 1))).cause())
    }

    @Test
    fun an_unreadable_audio_service_is_unknown() {
        assertEquals(StuckCause.UNKNOWN, report(after = null).cause())
    }

    @Test
    fun the_report_survives_the_binder_line() {
        val r = report(
            after = listOf(RecordingConfigFact(2000, 5555, 99, 6)),
            released = listOf(ReleasedCapture("VoIP; mic=1", 7, true, "IllegalStateException: stop, refused")),
        )
        val back = StrayReleaseReport.decode(r.encode())!!
        assertEquals(r.hostUid, back.hostUid)
        assertEquals(r.hostPid, back.hostPid)
        assertEquals(r.ownSessionIds, back.ownSessionIds)
        assertEquals(r.after, back.after)
        assertEquals(r.before, back.before)
        assertEquals(r.scrcpyKilled, back.scrcpyKilled)
        assertEquals(1, back.released.size)
        assertEquals(7, back.released[0].sessionId)
        assertEquals(true, back.released[0].wasStarted)
        assertTrue(back.released[0].error!!.startsWith("IllegalStateException"))
        assertEquals(StuckCause.OTHER_SHELL, back.cause())
    }

    @Test
    fun an_unreadable_before_and_after_stay_unreadable_across_the_line() {
        val back = StrayReleaseReport.decode(report(before = null, after = null).encode())!!
        assertNull(back.before)
        assertNull(back.after)
    }

    @Test
    fun a_refusal_crosses_the_line() {
        val r = StrayReleaseReport(2000, 1, "a recording is running", emptySet(), emptyList(), 0, null, null)
        assertEquals("a recording is running", StrayReleaseReport.decode(r.encode())!!.refusedBecause)
    }

    @Test
    fun garbage_and_empty_lines_decode_to_null() {
        assertNull(StrayReleaseReport.decode(null))
        assertNull(StrayReleaseReport.decode(""))
        assertNull(StrayReleaseReport.decode("hello"))
        assertNull(StrayReleaseReport.decode("v=9;host=x"))
    }

    @Test
    fun the_description_names_pids_sessions_and_what_was_released() {
        val text = report(after = listOf(RecordingConfigFact(2000, 5555, 99, 6))).describe()
        assertTrue(text, text.contains("5555"))
        assertTrue(text, text.contains("direct"))
        assertTrue(text, text.contains("session=7") || text.contains("7"))
    }
}
