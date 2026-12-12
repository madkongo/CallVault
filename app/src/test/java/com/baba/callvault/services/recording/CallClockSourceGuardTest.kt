/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * N2-128: the clock that places marks in the saved audio and the clock that bounds the wait for a recorder session must not
 * move when the user or the network changes the wall clock mid-call. Reads the two sources (the wall clock cannot be moved in
 * a JVM test); the arithmetic itself is covered by RecordingClockTest and OrphanRecorderSessionTest.
 */
class CallClockSourceGuardTest {

    private fun source(path: String): String =
        listOf(File("src/main/java/com/baba/callvault/$path"), File("app/src/main/java/com/baba/callvault/$path")).first { it.isFile }.readText()

    @Test
    fun the_recording_clock_counts_on_the_monotonic_clock_not_the_wall_clock() {
        val text = source("services/recording/RecordingClock.kt")
        assertFalse("RecordingClock reads the wall clock", "currentTimeMillis" in text)
        assertTrue("RecordingClock must default to SystemClock.elapsedRealtime", "elapsedRealtime" in text)
    }

    @Test
    fun the_session_ownership_wait_is_bounded_on_a_monotonic_clock() {
        val text = source("server/DaemonSessionOwnership.kt")
        assertFalse("the wait deadline reads the wall clock", "currentTimeMillis" in text)
    }
}
