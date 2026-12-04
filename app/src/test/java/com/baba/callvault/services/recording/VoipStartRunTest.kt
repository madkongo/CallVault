/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallAppIdentity.UidApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G03-A §2.3 / §2.5: one episode's start carried out step by step, with the real [StartSkipFlow] and the real identity
 * decision on the recorder's answer text. The scheduler is a manual queue standing in for the worker thread.
 */
class VoipStartRunTest {

    private val devyce = 10412
    private val teams = 10395
    private val apps = mapOf(devyce to UidApp.Pkg("io.devyce.client"), teams to UidApp.Pkg("com.microsoft.teams"))
    private val excluded = setOf("com.microsoft.teams")

    private fun verdict(answer: String) =
        CallAppIdentity.decide(CallCandidatesAnswer.parse(answer), { apps[it] ?: UidApp.Unknown }, excluded)

    private val teamsCall = "v1;cap=$teams:VC:false;play=$teams;mode=$teams;tel=empty;filtered=0;ms=2"
    private val devyceUnderTeamsMode = "v1;cap=$devyce:VC:false;play=$devyce;mode=$teams;tel=not-read;filtered=0;ms=2"

    private var clock = 0L

    private class Queue : VoipStartRun.Scheduler {
        val now = ArrayDeque<Runnable>()
        val delayed = LinkedHashMap<Runnable, Long>()
        var running = true
        override fun post(work: Runnable): Boolean { if (!running) return false; now.addLast(work); return true }
        override fun postDelayed(work: Runnable, delayMs: Long): Boolean { if (!running) return false; delayed[work] = delayMs; return true }
        override fun remove(work: Runnable) { now.remove(work); delayed.remove(work) }
        fun drain() { while (now.isNotEmpty()) now.removeFirst().run() }
        fun fireDelayed() { val due = delayed.keys.toList(); delayed.clear(); due.forEach { it.run() }; drain() }
    }

    private class Effects(val answers: ArrayDeque<CallAppIdentity.Verdict>, val duringRead: () -> Unit = {}) : VoipStartRun.Effects {
        val events = mutableListOf<String>()
        override fun read(run: VoipStartRun, purpose: StartSkipFlow.Purpose): CallAppIdentity.Verdict {
            events += "read $purpose"
            duringRead()
            return answers.removeFirst()
        }
        override fun proceed(run: VoipStartRun, read: CallAppIdentity.Verdict, confirmTookMs: Long?, trigger: String?) {
            events += "proceed ${read.identity.kind} ${read.identity.label?.pkg} $trigger"
        }
        override fun skip(run: VoipStartRun, pkg: String, read: CallAppIdentity.Verdict, confirmTookMs: Long, trigger: String) {
            events += "skip $pkg $trigger"
        }
        override fun reverse(run: VoipStartRun, read: CallAppIdentity.Verdict) { events += "reverse ${read.identity.label?.pkg}" }
        override fun endedUndecided(run: VoipStartRun) { events += "ended undecided" }
        override fun stepFailed(run: VoipStartRun, step: VoipStartRun.StepName, failure: VoipStartRun.StepFailure, final: Boolean) { events += "failed ${step.word} ${failure.label} final=$final" }
    }

    @Test fun `the #450 shape records at once, attributed to Devyce, although Teams is switched off`() {
        val q = Queue()
        val fx = Effects(ArrayDeque(listOf(verdict(devyceUnderTeamsMode))))
        val run = VoipStartRun(1, q, fx) { clock }
        assertTrue(run.begin())
        q.drain()
        assertEquals(listOf("read R1", "proceed DISAGREE io.devyce.client null"), fx.events)
    }

    @Test fun `a confirmed Teams call is skipped only after the second read, and nothing proceeds before it`() {
        val q = Queue()
        val fx = Effects(ArrayDeque(listOf(verdict(teamsCall), verdict(teamsCall))))
        val run = VoipStartRun(1, q, fx) { clock }
        run.begin(); q.drain()
        assertEquals(listOf("read R1"), fx.events)
        q.fireDelayed()
        assertEquals(listOf("read R1", "read R2", "skip com.microsoft.teams timer"), fx.events)
    }

    @Test fun `an audio change during R1 is queued once and runs R2 right after R1, before the timer`() {
        val q = Queue()
        lateinit var run: VoipStartRun
        var fired = false
        val fx = Effects(ArrayDeque(listOf(verdict(teamsCall), verdict(devyceUnderTeamsMode)))) {
            if (!fired) { fired = true; run.onAudioChange(); run.onAudioChange() }
        }
        run = VoipStartRun(1, q, fx) { clock }
        run.begin(); q.drain()
        assertEquals(listOf("read R1", "read R2", "proceed DISAGREE io.devyce.client change"), fx.events)
    }

    @Test fun `a skipped call reverses on the first change that shows another app`() {
        val q = Queue()
        val fx = Effects(ArrayDeque(listOf(verdict(teamsCall), verdict(teamsCall), verdict(devyceUnderTeamsMode))))
        val run = VoipStartRun(1, q, fx) { clock }
        run.begin(); q.drain(); q.fireDelayed()
        run.onAudioChange(); q.drain()
        assertEquals("reverse io.devyce.client", fx.events.last())
    }

    @Test fun `an ended episode does nothing more, queued or delayed`() {
        val q = Queue()
        val fx = Effects(ArrayDeque(listOf(verdict(teamsCall), verdict(teamsCall))))
        val run = VoipStartRun(1, q, fx) { clock }
        run.begin(); q.drain()
        run.end()
        q.fireDelayed()
        run.onAudioChange(); q.drain()
        // The one thing an ended episode still does: say once that it ended undecided (aeca5ab5f).
        assertEquals(listOf("read R1", "ended undecided"), fx.events)
        assertTrue(run.ended)
    }

    @Test fun `a stopped worker refuses the start and says so`() {
        val q = Queue().apply { running = false }
        val run = VoipStartRun(1, q, Effects(ArrayDeque())) { clock }
        assertFalse(run.begin())
    }

    @Test fun `a call that ends while its skip is being confirmed gets one outcome, and nothing else runs`() {
        val q = Queue()
        val fx = Effects(ArrayDeque(listOf(verdict(teamsCall), verdict(teamsCall))))
        val run = VoipStartRun(1, q, fx) { clock }
        run.begin(); q.drain()
        run.end(); run.end()
        q.drain(); q.fireDelayed()
        assertEquals(listOf("read R1", "ended undecided"), fx.events)
    }

    @Test fun `a call that ends after its start was decided gets no extra outcome from the run`() {
        val q = Queue()
        val fx = Effects(ArrayDeque(listOf(verdict(devyceUnderTeamsMode))))
        val run = VoipStartRun(1, q, fx) { clock }
        run.begin(); q.drain()
        run.end(); q.drain()
        assertEquals(listOf("read R1", "proceed DISAGREE io.devyce.client null"), fx.events)
    }

    @Test fun `a read that throws is UNKNOWN and records, and never kills the worker thread`() {
        val q = Queue()
        val fx = object : VoipStartRun.Effects {
            val events = mutableListOf<String>()
            override fun read(run: VoipStartRun, purpose: StartSkipFlow.Purpose): CallAppIdentity.Verdict = throw IllegalStateException("boom")
            override fun proceed(run: VoipStartRun, read: CallAppIdentity.Verdict, confirmTookMs: Long?, trigger: String?) { events += "proceed ${read.identity.kind}" }
            override fun skip(run: VoipStartRun, pkg: String, read: CallAppIdentity.Verdict, confirmTookMs: Long, trigger: String) { events += "skip" }
            override fun reverse(run: VoipStartRun, read: CallAppIdentity.Verdict) { events += "reverse" }
            override fun endedUndecided(run: VoipStartRun) { events += "ended" }
            override fun stepFailed(run: VoipStartRun, step: VoipStartRun.StepName, failure: VoipStartRun.StepFailure, final: Boolean) { events += "failed ${step.word}" }
        }
        VoipStartRun(1, q, fx) { clock }.begin()
        q.drain()
        assertEquals(listOf("proceed UNKNOWN"), fx.events)
    }

    private class Throwing(val proceedThrows: Int, val skipThrows: Boolean = false, val answers: List<CallAppIdentity.Verdict>) : VoipStartRun.Effects {
        val events = mutableListOf<String>()
        private var proceeds = 0
        private val queue = ArrayDeque(answers)
        override fun read(run: VoipStartRun, purpose: StartSkipFlow.Purpose) = queue.removeFirst()
        override fun proceed(run: VoipStartRun, read: CallAppIdentity.Verdict, confirmTookMs: Long?, trigger: String?) {
            if (++proceeds <= proceedThrows) throw IllegalStateException("boom secret-name")
            events += "proceed"
        }
        override fun skip(run: VoipStartRun, pkg: String, read: CallAppIdentity.Verdict, confirmTookMs: Long, trigger: String) {
            if (skipThrows) throw SecurityException("nope")
            events += "skip"
        }
        override fun reverse(run: VoipStartRun, read: CallAppIdentity.Verdict) = Unit
        override fun endedUndecided(run: VoipStartRun) = Unit
        override fun stepFailed(run: VoipStartRun, step: VoipStartRun.StepName, failure: VoipStartRun.StepFailure, final: Boolean) { events += "failed ${step.word} ${failure.label} final=$final" }
    }

    @Test fun `a start that throws gets ONE more attempt, which records`() {
        val q = Queue()
        val fx = Throwing(proceedThrows = 1, answers = listOf(verdict(devyceUnderTeamsMode)))
        VoipStartRun(1, q, fx) { clock }.begin()
        q.drain()
        assertEquals(listOf("failed start IllegalStateException final=false", "proceed"), fx.events)
    }

    @Test fun `a start that throws twice is said, counts only, and ends in a failed outcome, no third try`() {
        val q = Queue()
        val fx = Throwing(proceedThrows = 5, answers = listOf(verdict(devyceUnderTeamsMode)))
        VoipStartRun(1, q, fx) { clock }.begin()
        q.drain()
        assertEquals(listOf("failed start IllegalStateException final=false", "failed start IllegalStateException final=true"), fx.events)
        assertTrue(fx.events.none { it.contains("secret-name") })
    }

    @Test fun `a skip that throws is said and ends in a failed outcome`() {
        val q = Queue()
        val fx = Throwing(proceedThrows = 0, skipThrows = true, answers = listOf(verdict(teamsCall), verdict(teamsCall)))
        VoipStartRun(1, q, fx) { clock }.begin()
        q.drain(); q.fireDelayed()
        assertEquals(listOf("failed skip SecurityException final=true"), fx.events)
    }

    @Test fun `a retry that does not answer in 2000 ms is abandoned, so its late start can open nothing`() {
        val q = Queue()
        val release = java.util.concurrent.CountDownLatch(1)
        var calls = 0
        val fx = object : VoipStartRun.Effects {
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            override fun read(run: VoipStartRun, purpose: StartSkipFlow.Purpose) = verdict(devyceUnderTeamsMode)
            override fun proceed(run: VoipStartRun, read: CallAppIdentity.Verdict, confirmTookMs: Long?, trigger: String?) {
                if (++calls == 1) throw IllegalStateException("x")
                // A binder call cannot be interrupted: the abandoned retry's call returns on its own time.
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS) } catch (e: InterruptedException) { release.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            }
            override fun skip(run: VoipStartRun, pkg: String, read: CallAppIdentity.Verdict, confirmTookMs: Long, trigger: String) = Unit
            override fun reverse(run: VoipStartRun, read: CallAppIdentity.Verdict) = Unit
            override fun endedUndecided(run: VoipStartRun) = Unit
            override fun stepFailed(run: VoipStartRun, step: VoipStartRun.StepName, failure: VoipStartRun.StepFailure, final: Boolean) { events += "${failure.label} $final" }
            val late = java.util.concurrent.CountDownLatch(1)
            override fun startCompletedLate(run: VoipStartRun) { events += "late"; late.countDown() }
        }
        val run = VoipStartRun(1, q, fx) { clock }
        run.begin(); q.drain()
        release.countDown()
        assertTrue(run.startAbandoned)
        assertTrue("the abandoned retry's late return is said", fx.late.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(listOf("IllegalStateException false", "TimedOut true", "late"), fx.events.toList())
    }
}
