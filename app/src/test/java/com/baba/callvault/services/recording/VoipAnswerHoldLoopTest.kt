/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.RecorderServiceImpl.Companion.VOIP_ANSWERED
import com.baba.callvault.server.RecorderServiceImpl.Companion.VOIP_NO_NOTIFICATION
import com.baba.callvault.server.RecorderServiceImpl.Companion.VOIP_NO_TIMER
import com.baba.callvault.server.RecorderServiceImpl.Companion.VOIP_RINGING
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import com.baba.callvault.server.RecorderServiceImpl
import com.baba.callvault.server.VoipCallerName

/**
 * Review N17 (OP9, rf4, 2026-11-19): a WhatsApp call rang 22 s with "Start when they answer" on and was never
 * answered. "Recording started." showed at the first ring, the outcome said ENDED_BEFORE_CAPTURE, and 15 ms after
 * the outcome a new "held until the call is answered" line was written for a call that was already over.
 */
class VoipAnswerHoldLoopTest {

    /** Scripted host answers; [endsDuringPoll] = the call ends while that poll (1-based) is still in the binder. */
    private class FakeHost(private val answers: List<Int?>, private val endsDuringPoll: Int? = null) : VoipAnswerHoldLoop.Host {
        val events = mutableListOf<String>()
        var live = true
        private var polls = 0

        override fun isLive(): Boolean = live
        override fun poll(): VoipAnswerPoll.Result {
            polls++
            if (polls == endsDuringPoll) live = false
            if (polls > answers.size) { live = false; return VoipAnswerPoll.Result.Done(answers.last(), 0) }
            return VoipAnswerPoll.Result.Done(answers[polls - 1], 0)
        }
        override fun ringAnswered(): Boolean = false
        override suspend fun awaitRingAnswer(ms: Long): Boolean { delay(ms); return false }
        override fun setHeld(hold: Boolean): Boolean {
            if (!live) return false
            events += "held:$hold"
            return true
        }
        override fun recordingFromNow(): Boolean {
            if (!live) return false
            events += "started"
            return true
        }
        override fun record(line: com.baba.callvault.utils.safelog.SafeLine) { events += "log:" + line.render().substringAfter("app call answer hold: ").substringBefore(" (") }
        override fun debug(line: String) = Unit
        override fun learnedAnswerSignal() { events += "learned" }
    }

    @Test
    fun `a poll that returns after the call ended arms no new hold and writes no held line`() = runTest {
        // The rf4 log: ringing (held), then the call ended while the next poll was in the binder; that poll came back
        // "no notification" (WhatsApp removes it at hang-up) and the old loop logged "held" again.
        val host = FakeHost(listOf(VOIP_RINGING, VOIP_NO_NOTIFICATION), endsDuringPoll = 2)
        VoipAnswerHoldLoop(host, normalMode = false, now = { 0L }).run()
        assertEquals(listOf("held:true", "log:held until the call is answered"), host.events)
    }

    @Test
    fun `a held call says recording started at the answer, not at the ring`() = runTest {
        val host = FakeHost(listOf(VOIP_RINGING, VOIP_RINGING, VOIP_ANSWERED))
        VoipAnswerHoldLoop(host, normalMode = false, now = { 0L }).run()
        assertEquals(
            listOf("held:true", "log:held until the call is answered", "held:false", "started", "log:released after 3 polls: call answered"),
            host.events,
        )
    }

    @Test
    fun `a call that is never held says recording started at once`() = runTest {
        val host = FakeHost(listOf(VOIP_NO_TIMER))
        VoipAnswerHoldLoop(host, normalMode = false, now = { 0L }).run()
        assertEquals(listOf("started", "log:not held: this app's notification shows no call timer"), host.events)
    }

    @Test
    fun `an unanswered call never says recording started`() = runTest {
        val host = FakeHost(listOf(VOIP_RINGING, VOIP_RINGING, VOIP_RINGING), endsDuringPoll = 3)
        VoipAnswerHoldLoop(host, normalMode = false, now = { 0L }).run()
        assertTrue(host.events.toString(), "started" !in host.events)
        assertEquals(1, host.events.count { it == "log:held until the call is answered" })
    }

    @Test
    fun `a learning poll proves the signal on ringing then answered and never holds or announces`() = runTest {
        val host = FakeHost(listOf(VOIP_NO_NOTIFICATION, VOIP_RINGING, VOIP_RINGING, VOIP_ANSWERED))
        VoipAnswerHoldLoop(host, normalMode = true, now = { 0L }).learn()
        assertEquals(listOf("learned"), host.events)
    }

    @Test
    fun `a learning poll that reads answered without a ring before it learns nothing`() = runTest {
        val host = FakeHost(listOf(VOIP_NO_NOTIFICATION, VOIP_ANSWERED, VOIP_ANSWERED))
        VoipAnswerHoldLoop(host, normalMode = true, now = { 0L }).learn()
        assertEquals(emptyList<String>(), host.events)
    }

    @Test
    fun `a learning poll stops when the call ends during a poll and learns nothing from it`() = runTest {
        val host = FakeHost(listOf(VOIP_RINGING, VOIP_ANSWERED), endsDuringPoll = 2)
        VoipAnswerHoldLoop(host, normalMode = true, now = { 0L }).learn()
        assertEquals(emptyList<String>(), host.events)
    }

    @Test
    fun `a learning poll gives up after the longest hold`() = runTest {
        var clock = 0L
        val host = FakeHost(List(5) { VOIP_RINGING })
        // Each look at the clock moves it past the ceiling after the first poll.
        VoipAnswerHoldLoop(host, normalMode = true, now = { clock.also { clock += VoipAnswerHold.MAX_HOLD_MS } }).learn()
        assertEquals(emptyList<String>(), host.events)
    }

    @Test
    fun `an app that is already proven is held in normal mode with the ordinary loop`() = runTest {
        val host = FakeHost(listOf(VOIP_RINGING, VOIP_ANSWERED))
        VoipAnswerHoldLoop(host, normalMode = true, now = { 0L }).run()
        assertTrue(host.events.toString(), host.events.first() == "held:true" && "started" in host.events)
    }

    @Test
    fun `a call that ends while still held is discarded as unanswered, not as ended before capture`() {
        // rf4: 286 ms of audio before the hold, far side never heard, then 22 s of ringing. The outcome must say
        // UNANSWERED: ENDED_BEFORE_CAPTURE told the owner the capture failed to start.
        assertEquals(
            VoipOutcome.Reason.UNANSWERED,
            VoipAnswerHold.endDiscardReason(unanswered = true, wroteAnything = true, recordedMs = 286L, farHeard = false),
        )
        assertEquals(
            VoipOutcome.Reason.UNANSWERED,
            VoipAnswerHold.endDiscardReason(unanswered = true, wroteAnything = false, recordedMs = 0L, farHeard = false),
        )
        assertEquals(
            VoipOutcome.Reason.ENDED_BEFORE_CAPTURE,
            VoipAnswerHold.endDiscardReason(unanswered = false, wroteAnything = true, recordedMs = 286L, farHeard = false),
        )
        assertNull(VoipAnswerHold.endDiscardReason(unanswered = false, wroteAnything = true, recordedMs = 60_000L, farHeard = true))
    }

    @Test
    fun `the coordinator shows recording started at the start only when no hold applies`() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val source = File(root, "com/baba/callvault/services/recording/VoipRecordingCoordinator.kt").readText()
        val calls = Regex("""showRecordingStarted\(\)""").findAll(source).count()
        assertEquals("showRecordingStarted() calls in the coordinator", 2, calls)
        assertTrue(source.contains("if (!holdApplies) RecordingNotificationHelper(context).showRecordingStarted()"))
    }

    // ---- #545 S3 H1: the real notification reader behind the loop, on a ROM without `cmd notification list` ----

    private val ringing = "NotificationRecord(0x1 pkg=com.whatsapp user=UserHandle{0} id=1 flags=0x62 category=call android.showChronometer=Boolean (false))"
    private val answered = ringing.replace("(false)", "(true)")

    /** A host whose poll is the production reader (VoipCallerName.answerState mapped as the daemon maps it); [clock] is the test's virtual time. */
    private class ReaderHost(val clock: () -> Long) : VoipAnswerHoldLoop.Host {
        val events = mutableListOf<String>()
        var live = true
        var polls = 0
        override fun isLive(): Boolean = live && polls < 400
        override fun poll(): VoipAnswerPoll.Result {
            polls++
            return VoipAnswerPoll.Result.Done(RecorderServiceImpl.answerCode(VoipCallerName.answerState("com.whatsapp")), 0)
        }
        override fun ringAnswered(): Boolean = false
        override suspend fun awaitRingAnswer(ms: Long): Boolean { delay(ms); return false }
        override fun setHeld(hold: Boolean): Boolean { events += "held:$hold"; return true }
        override fun recordingFromNow(): Boolean { events += "started"; return true }
        override fun record(line: com.baba.callvault.utils.safelog.SafeLine) { events += "log:" + line.render().substringAfter("app call answer hold: ").substringBefore(" (") }
        override fun debug(line: String) = Unit
    }

    @Test
    fun `list unavailable, ringing then answered, the call is released within one throttle window of the pickup`() = runTest {
        var pickupAt = 0L
        VoipCallerName.installForTest(
            clock = { currentTime },
            shell = { null },
            dump = { if (currentTime < 8_000L) ringing else answered.also { if (pickupAt == 0L) pickupAt = currentTime } },
        )
        try {
            val host = ReaderHost { currentTime }
            VoipAnswerHoldLoop(host, normalMode = false, now = { currentTime }).run()
            assertEquals(listOf("held:true", "log:held until the call is answered", "held:false", "started"), host.events.take(4))
            assertTrue("released after ${currentTime} ms; the pickup was at 8000", currentTime in 8_000L..10_600L)
            assertTrue(host.events.toString(), host.events.last().endsWith("call answered"))
        } finally {
            VoipCallerName.restoreProduction()
        }
    }

    @Test
    fun `list unavailable and the dump fails, so the notice is unknown and the hold is released, not kept to two minutes`() = runTest {
        VoipCallerName.installForTest(clock = { currentTime }, shell = { null }, dump = { null })
        try {
            val host = ReaderHost { currentTime }
            VoipAnswerHoldLoop(host, normalMode = false, now = { currentTime }).run()
            assertEquals(listOf("started", "log:not held: the host could not read the call notice"), host.events)
            assertEquals(1, host.polls)
        } finally {
            VoipCallerName.restoreProduction()
        }
    }

    @Test
    fun `a held ringing call whose dump later fails is released at once, never discarded as unanswered after two minutes`() = runTest {
        VoipCallerName.installForTest(clock = { currentTime }, shell = { null }, dump = { if (currentTime < 1_000L) ringing else null })
        try {
            val host = ReaderHost { currentTime }
            VoipAnswerHoldLoop(host, normalMode = false, now = { currentTime }).run()
            assertEquals("held:true", host.events.first())
            assertTrue(host.events.toString(), "started" in host.events)
            assertTrue("released at ${currentTime} ms", currentTime < 10_000L)
        } finally {
            VoipCallerName.restoreProduction()
        }
    }

    @Test
    fun `a list that works never runs the dump through the loop`() = runTest {
        var dumps = 0
        VoipCallerName.installForTest(
            clock = { currentTime },
            shell = { c -> if (c == VoipCallerName.LIST_COMMAND) "0|com.baba.callvault|4720|null|10200\nrc=0\n" else null },
            dump = { dumps++; null },
        )
        try {
            val host = ReaderHost { currentTime }
            host.live = true
            VoipAnswerHoldLoop(host, normalMode = false, now = { currentTime }).run()
            assertEquals(0, dumps)
        } finally {
            VoipCallerName.restoreProduction()
        }
    }
}
