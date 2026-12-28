/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffDrainThreadTest {
    @Test fun urgentRequestPrecedesSegmentsOnEachDrain() {
        repeat(2) {
            val events = mutableListOf<Pair<Thread, String>>()
            val drain = handoffDrainThread(requestPriority = { priority ->
                events.add(Thread.currentThread() to "priority $priority")
            }) {
                repeat(2) { segment -> events.add(Thread.currentThread() to "segment $segment") }
            }

            assertNull(runDrain(drain))
            assertEquals("cv-handoff-drain", drain.name)
            assertTrue(drain.isDaemon)
            assertEquals(
                listOf(drain to "priority ${Process.THREAD_PRIORITY_URGENT_AUDIO}", drain to "segment 0", drain to "segment 1"),
                events,
            )
        }
    }

    @Test fun pendingStopStillReachesSupervisorAfterAnyDenial() {
        for (denial in listOf(SecurityException(), AssertionError())) {
            val events = mutableListOf<String>()
            var stopPending = false
            val drain = handoffDrainThread(requestPriority = {
                events.add("request")
                stopPending = true
                throw denial
            }) {
                events.add(if (stopPending) "stop" else "run")
            }

            assertNull(runDrain(drain))
            assertEquals(listOf("request", "stop"), events)
        }
    }

    @Test fun supervisorFailureEscapesAfterDeniedRequest() {
        val sentinel = IllegalStateException()
        var attempts = 0
        val drain = handoffDrainThread(requestPriority = {
            attempts++
            throw SecurityException()
        }) { throw sentinel }

        assertSame(sentinel, runDrain(drain))
        assertEquals(1, attempts)
    }

    private fun runDrain(drain: Thread): Throwable? {
        var failure: Throwable? = null
        drain.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> failure = error }
        drain.start()
        drain.join(5_000)
        assertFalse("Drain did not exit", drain.isAlive)
        return failure
    }
}
