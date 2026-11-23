/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review C110: a stop whose encoder had not finished by the deadline is not a clean stop. The engine must be told, so it
 * does not close the output or publish a file the encoder is still writing.
 */
class HandoffStopFinalisedTest {

    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)

    @After
    fun reset() {
        HandoffReceiver.setEncodeThreadForTest(null)
        HandoffReceiver.abort()
    }

    @Test
    fun stop_reports_not_finalised_when_the_encoder_is_still_running_after_the_wait() {
        val release = CountDownLatch(1)
        val encoder = Thread { release.await() }.apply { isDaemon = true; start() }
        HandoffReceiver.begin(target)
        HandoffReceiver.setEncodeThreadForTest(encoder)

        val finalised = HandoffReceiver.stop(joinMs = 50)
        release.countDown()

        assertFalse("the encoder was still running: not a clean stop", finalised)
        assertFalse(HandoffReceiver.isLive)
    }

    @Test
    fun stop_reports_finalised_when_the_encoder_has_finished() {
        val encoder = Thread { }.apply { isDaemon = true; start(); join() }
        HandoffReceiver.begin(target)
        HandoffReceiver.setEncodeThreadForTest(encoder)

        assertTrue(HandoffReceiver.stop(joinMs = 50))
    }

    @Test
    fun stop_reports_finalised_when_there_was_no_encoder() {
        HandoffReceiver.begin(target)
        assertTrue(HandoffReceiver.stop(joinMs = 50))
    }

    @Test
    fun a_clean_stop_publishes_and_closes_the_output() {
        assertEquals(HandoffStopPlan.Action.PUBLISH, HandoffStopPlan.of(finalised = true, discard = false, daemonStopped = true))
    }

    @Test
    fun an_unfinalised_stop_leaves_the_file_for_the_rescue_worker_and_keeps_the_output_open() {
        val plan = HandoffStopPlan.of(finalised = false, discard = false, daemonStopped = true)
        assertEquals(HandoffStopPlan.Action.LEAVE_FOR_RESCUE, plan)
        assertFalse(plan.closesOutput)
        assertFalse(plan.publishes)
    }

    @Test
    fun an_unfinalised_discard_waits_for_the_call_end_release_like_an_unconfirmed_stop() {
        assertEquals(HandoffStopPlan.Action.KEEP_FOR_CALL_END, HandoffStopPlan.of(finalised = false, discard = true, daemonStopped = true))
    }

    @Test
    fun a_discard_whose_daemon_stop_failed_waits_for_the_call_end_release() {
        assertEquals(HandoffStopPlan.Action.KEEP_FOR_CALL_END, HandoffStopPlan.of(finalised = true, discard = true, daemonStopped = false))
    }

    @Test
    fun a_finalised_discard_discards() {
        assertEquals(HandoffStopPlan.Action.DISCARD, HandoffStopPlan.of(finalised = true, discard = true, daemonStopped = true))
    }

    @Test
    fun a_failed_daemon_stop_does_not_stop_a_normal_publish() {
        assertEquals(HandoffStopPlan.Action.PUBLISH, HandoffStopPlan.of(finalised = true, discard = false, daemonStopped = false))
    }
}
