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

class StrayReleaseTest {

    private class Cap(override val sessionId: Int, val log: MutableList<String>) : CaptureHandle {
        override val label = "cap$sessionId"
        private var released = false
        override fun isReleased() = released
        override fun isStarted() = true
        override fun stop() { log += "stop$sessionId" }
        override fun release() { log += "release$sessionId"; released = true }
    }

    @Test
    fun a_recording_in_progress_is_never_touched() {
        val log = mutableListOf<String>()
        val reg = StrayCaptureRegistry().also { it.register(Cap(1, log)) }
        val r = StrayRelease.run(2000, 10, busyReason = { "a recording is running" }, registry = reg, killScrcpyChildren = { log += "kill"; 1 }, readConfigs = { log += "read"; emptyList() })
        assertTrue(r.refusedBecause!!.contains("recording"))
        assertEquals(emptyList<String>(), log)
        assertEquals(emptyList<ReleasedCapture>(), r.released)
    }

    @Test
    fun it_looks_before_releases_kills_the_scrcpy_child_and_looks_again() {
        val log = mutableListOf<String>()
        val reg = StrayCaptureRegistry().also { it.register(Cap(1, log)); it.register(Cap(2, log)) }
        var reads = 0
        val r = StrayRelease.run(2000, 10, { null }, reg, { log += "kill"; 1 }, {
            log += "read"
            if (reads++ == 0) listOf(RecordingConfigFact(2000, 10, 1, 1)) else emptyList()
        })
        assertEquals(listOf("read", "stop1", "release1", "stop2", "release2", "kill", "read"), log)
        assertNull(r.refusedBecause)
        assertEquals(setOf(1, 2), r.ownSessionIds)
        assertEquals(2, r.released.size)
        assertEquals(1, r.scrcpyKilled)
        assertEquals(listOf(RecordingConfigFact(2000, 10, 1, 1)), r.before)
        assertEquals(emptyList<RecordingConfigFact>(), r.after)
        assertEquals(StuckCause.ORPHAN, r.cause())
    }

    @Test
    fun a_capture_opened_while_it_looks_is_not_released() {
        val log = mutableListOf<String>()
        val reg = StrayCaptureRegistry().also { it.register(Cap(1, log)) }
        val r = StrayRelease.run(2000, 10, { null }, reg, { 0 }, { reg.register(Cap(2, log)); emptyList() })
        assertEquals("only the capture seen when the check passed", listOf("stop1", "release1"), log)
        assertEquals(setOf(1), r.ownSessionIds)
        assertEquals(setOf(2), reg.liveSessionIds())
    }

    @Test
    fun a_recorder_that_becomes_busy_between_the_check_and_the_release_is_left_alone() {
        val log = mutableListOf<String>()
        val reg = StrayCaptureRegistry().also { it.register(Cap(1, log)) }
        var asked = 0
        val r = StrayRelease.run(2000, 10, { if (asked++ == 0) null else "a handoff record is held" }, reg, { log += "kill"; 1 }, { emptyList() })
        assertEquals("a handoff record is held", r.refusedBecause)
        assertEquals(emptyList<String>(), log)
        assertEquals(setOf(1), reg.liveSessionIds())
    }

    @Test
    fun an_unreadable_audio_service_is_reported_as_unreadable_not_empty() {
        val r = StrayRelease.run(2000, 10, { null }, StrayCaptureRegistry(), { 0 }, { null })
        assertNull(r.before)
        assertNull(r.after)
        assertEquals(StuckCause.UNKNOWN, r.cause())
    }

    @Test
    fun a_failing_reader_or_killer_does_not_stop_the_release() {
        val log = mutableListOf<String>()
        val reg = StrayCaptureRegistry().also { it.register(Cap(1, log)) }
        val r = StrayRelease.run(2000, 10, { null }, reg, { error("no pkill") }, { error("audio service gone") })
        assertEquals(listOf("stop1", "release1"), log)
        assertEquals(0, r.scrcpyKilled)
        assertNull(r.before)
    }
}
