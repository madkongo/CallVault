/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import java.io.FileDescriptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reviews C33 and C135: when the handoff capture ends for good in mid-call, the app is told at once, the recording is
 * no longer reported live, and a late delivery cannot start a second capture into the same output.
 */
class HandoffCaptureEndedTest {

    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)

    @After
    fun reset() = HandoffReceiver.abort()

    @Test
    fun a_spent_rebuild_budget_tells_the_app_and_drops_the_target() {
        val told = mutableListOf<String>()
        HandoffReceiver.begin(target, onCaptureEnded = { told += it.render() })

        HandoffReceiver.captureEndedForGood(AudioHandoffNative.DrainExit.INVALIDATED, HandoffEarlyEnd.Outcome.BUDGET_SPENT, rearms = 3)

        assertEquals(1, told.size)
        assertTrue(told.single(), "invalidated" in told.single())
        assertFalse(HandoffReceiver.isLive)
        assertFalse("a late delivery must find no target to start a second capture on", HandoffReceiver.hasPendingTarget)
    }

    @Test
    fun a_failed_rebuild_does_the_same() {
        val told = mutableListOf<String>()
        HandoffReceiver.begin(target, onCaptureEnded = { told += it.render() })

        HandoffReceiver.captureEndedForGood(AudioHandoffNative.DrainExit.INVALIDATED, HandoffEarlyEnd.Outcome.REBUILD_FAILED, rearms = 1)

        assertEquals(1, told.size)
        assertFalse(HandoffReceiver.hasPendingTarget)
    }

    @Test
    fun a_listener_that_throws_cannot_stop_the_rest_of_the_teardown() {
        HandoffReceiver.begin(target, onCaptureEnded = { throw IllegalStateException("engine gone") })

        HandoffReceiver.captureEndedForGood(AudioHandoffNative.DrainExit.INVALIDATED, HandoffEarlyEnd.Outcome.BUDGET_SPENT, rearms = 3)

        assertFalse(HandoffReceiver.hasPendingTarget)
        assertFalse(HandoffReceiver.isLive)
    }

    @Test
    fun without_a_listener_the_teardown_still_happens() {
        HandoffReceiver.begin(target)
        HandoffReceiver.captureEndedForGood(AudioHandoffNative.DrainExit.INVALIDATED, HandoffEarlyEnd.Outcome.BUDGET_SPENT, rearms = 3)
        assertFalse(HandoffReceiver.hasPendingTarget)
    }

    @Test
    fun a_normal_begin_still_holds_the_target() {
        HandoffReceiver.begin(target)
        assertTrue(HandoffReceiver.hasPendingTarget)
    }

    @Test
    fun an_end_that_lands_while_stop_is_waiting_is_a_normal_hang_up_and_tells_nobody() {
        val told = mutableListOf<String>()
        HandoffReceiver.begin(target, onCaptureEnded = { told += it.render() })
        val release = java.util.concurrent.CountDownLatch(1)
        val encoder = Thread { release.await() }.apply { isDaemon = true; start() }
        HandoffReceiver.setEncodeThreadForTest(encoder)
        val stopper = Thread { HandoffReceiver.stop(joinMs = 2_000) }.apply { start() }
        // wait until stop() has begun
        val deadline = System.currentTimeMillis() + 2_000
        while (!HandoffReceiver.isStopping && System.currentTimeMillis() < deadline) Thread.sleep(5)

        HandoffReceiver.captureEndedForGood(AudioHandoffNative.DrainExit.INVALIDATED, HandoffEarlyEnd.Outcome.REBUILD_FAILED, rearms = 1)

        release.countDown()
        stopper.join()
        assertTrue("a hang-up is not an early end: $told", told.isEmpty())
    }

    @Test
    fun a_new_recording_is_not_stopping() {
        HandoffReceiver.begin(target)
        HandoffReceiver.stop(joinMs = 10)
        HandoffReceiver.begin(target)
        assertFalse(HandoffReceiver.isStopping)
    }
}
