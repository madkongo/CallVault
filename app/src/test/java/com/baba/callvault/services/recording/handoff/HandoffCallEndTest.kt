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
import org.junit.Assert.assertTrue
import org.junit.Test
import com.baba.callvault.services.recording.handoff.HandoffCallEnd.Verdict

/**
 * Review C33 (fix round 2): the track can drop at hang-up and the recorder refuse the re-arm before the call-ended event
 * reaches the release. Before calling that an early end, ask whether the call is over, and give the event a moment to arrive.
 */
class HandoffCallEndTest {

    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)

    @After
    fun reset() {
        HandoffReceiver.callEndWaitMsForTest = HandoffCallEnd.DEFAULT_WAIT_MS
        HandoffReceiver.abort()
    }

    @Test
    fun `a stop that is already requested ends it at once without waiting`() {
        var slept = 0L
        val v = HandoffCallEnd.settle({ true }, stopRequested = { true }, sleep = { slept += it })
        assertEquals(Verdict.CALL_ENDED, v)
        assertEquals(0L, slept)
    }

    @Test
    fun `a call that is over by the time it is asked is a normal end`() {
        assertEquals(Verdict.CALL_ENDED, HandoffCallEnd.settle({ false }, { false }, sleep = {}))
    }

    @Test
    fun `a call that ends within the wait is a normal end`() {
        var asks = 0
        assertEquals(Verdict.CALL_ENDED, HandoffCallEnd.settle({ ++asks < 4 }, { false }, sleep = {}))
    }

    @Test
    fun `a stop that arrives during the wait is a normal end`() {
        var asks = 0
        assertEquals(Verdict.CALL_ENDED, HandoffCallEnd.settle({ true }, { ++asks > 3 }, sleep = {}))
    }

    @Test
    fun `a call that is still up after the whole wait is a real early end, and the wait is bounded`() {
        var slept = 0L
        val v = HandoffCallEnd.settle({ true }, { false }, waitMs = 2_000, stepMs = 200, sleep = { slept += it })
        assertEquals(Verdict.CALL_UP, v)
        assertTrue("waited $slept", slept in 1_800..2_200)
    }

    @Test
    fun `when nothing can be read the end is uncertain after the same bounded wait`() {
        assertEquals(Verdict.UNCERTAIN, HandoffCallEnd.settle(null, { false }, sleep = {}))
        assertEquals(Verdict.UNCERTAIN, HandoffCallEnd.settle({ null }, { false }, sleep = {}))
        assertEquals(Verdict.UNCERTAIN, HandoffCallEnd.settle({ throw IllegalStateException("no permission") }, { false }, sleep = {}))
    }

    @Test
    fun `the receiver does not report an early end when the call is over`() {
        HandoffReceiver.callEndWaitMsForTest = 10
        val told = mutableListOf<String>()
        HandoffReceiver.begin(target, callUp = { false }, onCaptureEnded = { told += it.render() })

        val early = HandoffReceiver.endForGoodUnlessCallOver(AudioHandoffNative.DrainExit.STALLED, HandoffEarlyEnd.Outcome.REBUILD_FAILED, 1)

        assertEquals(false, early)
        assertTrue(told.toString(), told.isEmpty())
    }

    @Test
    fun `the receiver reports an early end when the call is still up`() {
        HandoffReceiver.callEndWaitMsForTest = 10
        val told = mutableListOf<String>()
        HandoffReceiver.begin(target, callUp = { true }, onCaptureEnded = { told += it.render() })

        val early = HandoffReceiver.endForGoodUnlessCallOver(AudioHandoffNative.DrainExit.STALLED, HandoffEarlyEnd.Outcome.REBUILD_FAILED, 1)

        assertEquals(true, early)
        assertEquals(1, told.size)
    }

    @Test
    fun `an uncertain call state still reports the early end`() {
        HandoffReceiver.callEndWaitMsForTest = 10
        val told = mutableListOf<String>()
        HandoffReceiver.begin(target, callUp = null, onCaptureEnded = { told += it.render() })

        assertEquals(true, HandoffReceiver.endForGoodUnlessCallOver(AudioHandoffNative.DrainExit.STALLED, HandoffEarlyEnd.Outcome.BUDGET_SPENT, 3))
        assertEquals(1, told.size)
    }
}
