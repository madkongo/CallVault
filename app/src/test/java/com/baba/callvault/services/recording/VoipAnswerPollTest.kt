/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.RecorderServiceImpl.Companion.VOIP_ANSWERED
import com.baba.callvault.server.RecorderServiceImpl.Companion.VOIP_NO_NOTIFICATION
import com.baba.callvault.server.RecorderServiceImpl.Companion.VOIP_RINGING
import com.baba.callvault.services.recording.VoipAnswerPoll.Result.Done
import com.baba.callvault.services.recording.VoipAnswerPoll.Result.Unknown
import com.baba.callvault.services.recording.VoipAnswerPoll.UnknownKind
import com.baba.callvault.utils.safelog.SafeLine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G03 design §5.2 (N2-060): the answer-hold poll is bounded, an UNKNOWN poll is never "still ringing", and a ring answer
 * releases within one loop turn. Each row of the design's table, through the real loop and the real [BoundedCall].
 */
class VoipAnswerPollTest {

    @After fun tearDown() = BoundedCall.forgetForTest()

    // ---- VoipAnswerPoll.bounded, the real BoundedCall ----

    @Test
    fun `an answer is Done and carries its duration`() {
        var clock = 100L
        val r = VoipAnswerPoll.bounded(nowMs = { clock.also { clock += 340 } }) { VOIP_RINGING }
        assertEquals(Done(VOIP_RINGING, 340), r)
    }

    @Test
    fun `no answer to give (an older host or no recorder) is Done with null, as before`() {
        assertEquals(Done(null, 0), VoipAnswerPoll.bounded(nowMs = { 0L }) { null })
    }

    @Test
    fun `a poll that throws is UNKNOWN, not no answer`() {
        val r = VoipAnswerPoll.bounded(nowMs = { 0L }) { throw IllegalStateException("binder died") }
        assertEquals(Unknown(UnknownKind.THREW, 0), r)
    }

    @Test
    fun `a poll that outlives its cap is UNKNOWN timed out, and one still in the binder makes the next BUSY`() {
        val hold = CountDownLatch(1)
        try {
            // A binder call cannot be interrupted: this work ignores the interrupt the cap's expiry sends, as the real one does.
            val stuck = {
                var released = false
                while (!released) released = try { hold.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) { false }
                VOIP_ANSWERED
            }
            val first = VoipAnswerPoll.bounded(capMs = 30, nowMs = { 0L }, ask = stuck)
            assertEquals(UnknownKind.TIMED_OUT, (first as Unknown).kind)
            val second = VoipAnswerPoll.bounded(capMs = 30, nowMs = { 0L }) { VOIP_ANSWERED }
            assertEquals(UnknownKind.BUSY, (second as Unknown).kind)
        } finally {
            hold.countDown()
        }
    }

    // ---- the loop ----

    /** Scripted poll results; [ringAtWait] = the ring listener answers during that wait (1-based); null = never. */
    private class Host(private val polls: List<VoipAnswerPoll.Result>, private val ringAtWait: Int? = null) : VoipAnswerHoldLoop.Host {
        val events = mutableListOf<String>()
        var live = true
        var pollCount = 0
        private var waits = 0
        override fun isLive() = live
        override fun poll(): VoipAnswerPoll.Result {
            pollCount++
            if (pollCount >= polls.size) { /* the script ends: the call ends after this poll */ }
            return polls[minOf(pollCount, polls.size) - 1].also { if (pollCount > polls.size) live = false }
        }
        override fun ringAnswered() = ringAtWait != null && waits >= ringAtWait
        override suspend fun awaitRingAnswer(ms: Long): Boolean { waits++; delay(ms); return ringAtWait == waits }
        override fun setHeld(hold: Boolean): Boolean { events += "held:$hold"; return true }
        override fun recordingFromNow(): Boolean { events += "started"; return true }
        override fun record(line: SafeLine) { events += "log:" + line.render().substringAfter("app call answer hold: ") }
        override fun debug(line: String) = Unit
        override fun learnedAnswerSignal() { events += "learned" }
    }

    @Test
    fun `an UNKNOWN poll after a ring releases the hold with the kind and duration (never still ringing)`() = runTest {
        for (kind in UnknownKind.entries) {
            val host = Host(listOf(Done(VOIP_RINGING, 40), Unknown(kind, 1_500)))
            VoipAnswerHoldLoop(host, normalMode = false, now = { 0L }).run()
            assertEquals(
                kind.name,
                listOf(
                    "held:true", "log:held until the call is answered (host said ringing, normal-mode=false)",
                    "held:false", "started",
                    "log:released after 2 polls: poll unknown ($kind) after 1500ms (0ms, max poll 1500ms, normal-mode=false)",
                ),
                host.events,
            )
        }
    }

    @Test
    fun `an UNKNOWN first poll is released at once, not held`() = runTest {
        val host = Host(listOf(Unknown(UnknownKind.TIMED_OUT, 1_500)))
        VoipAnswerHoldLoop(host, normalMode = false, now = { 0L }).run()
        assertEquals(listOf("started", "log:not held: poll unknown (TIMED_OUT) after 1500ms (normal-mode=false)"), host.events)
    }

    @Test
    fun `ringing holds, a no-notification grace holds, answered releases - the rows that were not UNKNOWN are unchanged`() = runTest {
        val host = Host(listOf(Done(VOIP_NO_NOTIFICATION, 10), Done(VOIP_RINGING, 20), Done(VOIP_ANSWERED, 30)))
        VoipAnswerHoldLoop(host, normalMode = false, now = { 0L }).run()
        assertEquals(3, host.pollCount)
        assertTrue(host.events.toString(), host.events.last().endsWith("(0ms, max poll 30ms, normal-mode=false)"))
        assertTrue(host.events.toString(), "started" in host.events)
    }

    @Test
    fun `the release line carries the longest poll, not the last`() = runTest {
        val host = Host(listOf(Done(VOIP_RINGING, 340), Done(VOIP_RINGING, 120), Done(VOIP_ANSWERED, 60)))
        VoipAnswerHoldLoop(host, normalMode = false, now = { 0L }).run()
        assertTrue(host.events.last(), host.events.last().contains("max poll 340ms"))
    }

    @Test
    fun `a ring answer during the wait releases in that turn, without another poll`() = runTest {
        val host = Host(listOf(Done(VOIP_RINGING, 40), Done(VOIP_RINGING, 40), Done(VOIP_RINGING, 40)), ringAtWait = 1)
        VoipAnswerHoldLoop(host, normalMode = false, now = { 0L }).run()
        assertEquals(1, host.pollCount)
        assertEquals(
            listOf(
                "held:true", "log:held until the call is answered (host said ringing, normal-mode=false)",
                "held:false", "started", "log:released after 1 polls: the ring listener saw the call answered (0ms, max poll 40ms, normal-mode=false)",
            ),
            host.events,
        )
    }

    @Test
    fun `a learning poll that reads UNKNOWN learns nothing and keeps asking`() = runTest {
        val host = Host(listOf(Done(VOIP_RINGING, 10), Unknown(UnknownKind.THREW, 5), Done(VOIP_ANSWERED, 10)))
        VoipAnswerHoldLoop(host, normalMode = true, now = { 0L }).learn()
        // The ring was seen on poll 1, the answer on poll 3: the unknown poll between changed nothing.
        assertEquals(3, host.pollCount)
        assertEquals(listOf("learned"), host.events)
    }

    // ---- RingAnswerSignal ----

    @Test
    fun `a completed signal answers a wait at once, with no time passing`() = runTest {
        val signal = RingAnswerSignal()
        signal.complete()
        assertTrue(signal.await(500, { false }))
        assertEquals(0L, currentTime)
    }

    @Test
    fun `the listener memory alone ends the wait within a slice`() = runTest {
        val signal = RingAnswerSignal()
        var answered = false
        val waiter = async { signal.await(500, { answered }) }
        delay(250); answered = true
        assertTrue(waiter.await())
        assertTrue("released within one slice of the answer", currentTime <= 250 + RingAnswerSignal.SLICE_MS)
    }

    @Test
    fun `no answer lets the whole interval pass and says no`() = runTest {
        val signal = RingAnswerSignal()
        assertFalse(signal.await(500, { false }))
        assertTrue(currentTime >= 500)
    }

    @Test
    fun `reset forgets an earlier call's answer`() = runTest {
        val signal = RingAnswerSignal()
        signal.complete()
        signal.reset()
        assertFalse(signal.isCompleted())
        assertFalse(signal.await(200, { false }))
    }
}
