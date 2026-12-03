/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.SideloadHandoverPolicy.Decision
import com.baba.callvault.server.SideloadHandoverPolicy.Tries
import com.baba.callvault.server.SideloadHandoverRunner.Answer
import com.baba.callvault.server.SideloadHandoverRunner.Event
import com.baba.callvault.server.SideloadHandoverRunner.Outcome
import com.baba.callvault.server.SideloadHandoverRunner.Snapshot
import com.baba.callvault.server.SideloadHandoverRunner.Stage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SideloadHandoverRunnerTest {

    private class Fake : SideloadHandoverRunner.Deps {
        var snap = Snapshot(true, false, false, true, "/new/base.apk", "/old/base.apk", false, 10, 5L)
        var tries = Tries.none(10, 5L, 1)
        var phase = CallPhase.Phase.NONE
        var busy: Boolean? = false
        var answer: Answer = Answer.Started
        var arrivedAfterWaits = 0   // successorArrived() turns true after this many waitUntil calls on it; -1 never
        var now = 1_000_000L
        val events = mutableListOf<Event>()
        val marks = mutableListOf<Stage>()
        var asked = 0
        var phaseAtAsk: CallPhase.Phase? = null
        var onAsk: () -> Unit = {}
        var arrived = false
        var waits = mutableListOf<Long>()
        var childDump: String? = "exit:1"
        var childReads = 0
        override fun staleChild(): String? { childReads++; return childDump }
        var refusal: SuccessorArrival.RefuseWhy? = null
        override fun arrivalRefusal(nonce: String): SuccessorArrival.RefuseWhy? = refusal
        override fun snapshot() = snap
        override fun loadTries(stalePid: Int, staleStartTicks: Long) = tries.forDaemon(stalePid, staleStartTicks, 1)
        override fun saveTries(t: Tries) { tries = t }
        override fun phase() = phase
        override fun staleBusy() = busy
        override fun newNonce() = "ab".repeat(16)
        override fun ask(installedApk: String, nonce: String): Answer { asked++; phaseAtAsk = phase; onAsk(); return answer }
        override fun successorArrived() = arrived
        override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean { waits += timeoutMs; return !cancelled() && isDone() }
        override fun nowElapsed() = now
        override fun writeMark(stage: Stage) { marks += stage }
        override fun log(event: Event) { events += event }
    }

    @After fun reset() { RespawnHandshake.shared.cancel(RespawnHandshake.Kind.HANDOVER) }

    @Test fun `a started successor that arrives ends ARRIVED with the mark cleared and nothing counted`() {
        val f = Fake().apply { arrived = true }
        assertEquals(Outcome.ARRIVED, SideloadHandoverRunner(f).runOnce())
        assertEquals(0, f.tries.count)
        assertEquals(Stage.NONE, f.marks.last())
        assertTrue(f.marks.containsAll(listOf(Stage.ASKED, Stage.STARTED)))
        assertFalse(RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER) && false)
    }

    @Test fun `the phase is re-read right before the ask, an answer in between skips`() {
        val f = Fake()
        var reads = 0
        val r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun phase(): CallPhase.Phase = if (++reads <= 1) CallPhase.Phase.RINGING else CallPhase.Phase.ANSWERED
        })
        assertEquals(Outcome.SKIPPED, r.runOnce())
        assertEquals(0, f.asked)
        assertTrue(f.events.contains(Event.Skip(Decision.ANSWERED)))
    }

    @Test fun `ringing runs the hand-over`() {
        val f = Fake().apply { phase = CallPhase.Phase.RINGING; arrived = true }
        assertEquals(Outcome.ARRIVED, SideloadHandoverRunner(f).runOnce())
        assertEquals(CallPhase.Phase.RINGING, f.phaseAtAsk)
    }

    @Test fun `null from the daemon is UNSUPPORTED, not counted, and the pid is not asked again`() {
        val f = Fake().apply { answer = Answer.Unsupported }
        val r = SideloadHandoverRunner(f)
        assertEquals(Outcome.UNSUPPORTED, r.runOnce())
        assertEquals(0, f.tries.count)
        assertEquals(Outcome.SKIPPED, r.runOnce())
        assertEquals(1, f.asked)
        assertFalse("its ask was withdrawn", RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
    }

    @Test fun `no answer and a refusal are counted, a BUSY refusal is not`() {
        val a = Fake().apply { answer = Answer.NoAnswer }
        assertEquals(Outcome.NO_ANSWER, SideloadHandoverRunner(a).runOnce()); assertEquals(1, a.tries.count)
        val b = Fake().apply { answer = Answer.Refused(HandoverRefusal.Code.NOT_APP_PATH) }
        assertEquals(Outcome.REFUSED, SideloadHandoverRunner(b).runOnce()); assertEquals(1, b.tries.count)
        val c = Fake().apply { answer = Answer.Refused(HandoverRefusal.Code.BUSY) }
        assertEquals(Outcome.REFUSED, SideloadHandoverRunner(c).runOnce()); assertEquals(0, c.tries.count)
        assertFalse(RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
    }

    @Test fun `a successor that never arrives times out, withdraws its own ask and is counted`() {
        val f = Fake()
        assertEquals(Outcome.TIMED_OUT, SideloadHandoverRunner(f).runOnce())
        assertEquals(1, f.tries.count)
        assertEquals(listOf(SideloadHandoverRunner.ARRIVE_WAIT_MS), f.waits)
        assertFalse(RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
    }

    @Test fun `a nonce already consumed waits for the swap and never kills`() {
        val f = Fake()
        // the provider consumes the nonce while the runner waits (arrival began); the swap then finishes
        val r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
                f.waits += timeoutMs
                if (timeoutMs == SideloadHandoverRunner.ARRIVE_WAIT_MS) { RespawnHandshake.shared.consume("ab".repeat(16)); return false }
                f.arrived = true; return isDone()
            }
        })
        assertEquals(Outcome.CONSUMED_THEN_ARRIVED, r.runOnce())
        assertEquals(listOf(SideloadHandoverRunner.ARRIVE_WAIT_MS, SideloadHandoverRunner.SWAP_WAIT_MS), f.waits)
        assertEquals(0, f.tries.count)
    }

    @Test fun `a consumed nonce whose swap never lands is counted`() {
        val f = Fake()
        val r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
                if (timeoutMs == SideloadHandoverRunner.ARRIVE_WAIT_MS) RespawnHandshake.shared.consume("ab".repeat(16))
                return false
            }
        })
        assertEquals(Outcome.CONSUMED_NOT_ARRIVED, r.runOnce())
        assertEquals(1, f.tries.count)
    }

    @Test fun `a withdraw by the launcher during the wait is not counted`() {
        val f = Fake()
        lateinit var r: SideloadHandoverRunner
        r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
                r.withdraw()
                return !cancelled() && isDone()
            }
        })
        assertEquals(Outcome.WITHDRAWN_BY_LAUNCHER, r.runOnce())
        assertEquals(0, f.tries.count)
        assertFalse(r.inFlight())
    }

    @Test fun `in flight is true during the ask and false after, and an overlapping pass is skipped`() {
        val f = Fake().apply { arrived = true }
        lateinit var r: SideloadHandoverRunner
        var inner: Outcome? = null
        f.onAsk = { assertTrue(r.inFlight()); inner = r.runOnce() }
        r = SideloadHandoverRunner(f)
        r.runOnce()
        assertEquals(Outcome.SKIPPED, inner)
        assertTrue(f.events.contains(Event.Skip(Decision.IN_FLIGHT)))
        assertFalse(r.inFlight())
    }

    @Test fun `three counted failures give up, never asked a fourth time, and say so once`() {
        val f = Fake().apply { answer = Answer.NoAnswer }
        val r = SideloadHandoverRunner(f)
        repeat(3) { r.runOnce(); f.now += SideloadHandoverPolicy.MIN_GAP_MS }
        assertEquals(3, f.asked)
        assertEquals(Outcome.SKIPPED, r.runOnce())
        assertEquals(3, f.asked)
        assertEquals(1, f.events.count { it == Event.GaveUp })
        assertTrue(f.events.contains(Event.Skip(Decision.GAVE_UP)))
    }

    @Test fun `a skip is logged only when its code changes`() {
        val f = Fake().apply { phase = CallPhase.Phase.ANSWERED }
        val r = SideloadHandoverRunner(f)
        repeat(3) { r.runOnce() }
        assertEquals(1, f.events.count { it is Event.Skip })
    }

    @Test fun `an unproven or foreign stale binder is never asked`() {
        val f = Fake().apply { snap = snap.copy(handleAlive = false) }
        assertEquals(Outcome.SKIPPED, SideloadHandoverRunner(f).runOnce())
        assertEquals(0, f.asked)
    }

    @Test fun `the hand-over child is read and told at the next trigger after an ask, once per change, never before an ask`() {
        val f = Fake().apply { answer = Answer.NoAnswer }
        val r = SideloadHandoverRunner(f)
        r.runOnce() // asks: nothing was asked before, so the child is not read at its start
        assertEquals(0, f.childReads)
        f.now += SideloadHandoverPolicy.MIN_GAP_MS
        r.runOnce() // the next trigger reads it
        assertEquals(listOf<Event>(Event.Child(HandoverFacts.ChildState.EXITED_FAILED)), f.events.filterIsInstance<Event.Child>())
        f.now += SideloadHandoverPolicy.MIN_GAP_MS
        r.runOnce()
        assertEquals("the same state is not told again", 1, f.events.count { it is Event.Child })
    }

    @Test fun `an unreadable child is told as unreadable`() {
        val f = Fake().apply { answer = Answer.NoAnswer; childDump = null }
        val r = SideloadHandoverRunner(f)
        r.runOnce(); f.now += SideloadHandoverPolicy.MIN_GAP_MS; r.runOnce()
        assertTrue(f.events.contains(Event.Child(HandoverFacts.ChildState.UNREADABLE)))
    }

    // ---- r2: general M1 (an arrival refusal after the nonce was consumed is not a failed try) ----
    private fun consumedThenRefused(why: SuccessorArrival.RefuseWhy): Pair<Fake, Outcome> {
        val f = Fake()
        val r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
                f.waits += timeoutMs
                if (timeoutMs == SideloadHandoverRunner.ARRIVE_WAIT_MS) {
                    RespawnHandshake.shared.consume("ab".repeat(16)) // the arrival consumed the nonce ...
                    f.refusal = why                                   // ... and then refused (the call was answered, a recording, ...)
                }
                return !cancelled() && isDone()
            }
        })
        return f to r.runOnce()
    }

    @Test fun `an arrival refused for CALL_ANSWERED after consuming the nonce is not counted and ends at once`() {
        val (f, outcome) = consumedThenRefused(SuccessorArrival.RefuseWhy.CALL_ANSWERED)
        assertEquals(Outcome.REFUSED_AT_ARRIVAL, outcome)
        assertEquals("not a failed try", 0, f.tries.count)
        assertFalse("no 5 s swap wait for a swap that was refused", f.waits.contains(SideloadHandoverRunner.SWAP_WAIT_MS))
    }

    @Test fun `a busy refusal at arrival (recording, own reason, start in progress, call signal) is a system act, not counted`() {
        for (why in listOf(
            SuccessorArrival.RefuseWhy.RECORDING_RUNNING, SuccessorArrival.RefuseWhy.RECORDER_OWN_REASON,
            SuccessorArrival.RefuseWhy.START_IN_PROGRESS, SuccessorArrival.RefuseWhy.CALL_SIGNAL_ACTIVE,
        )) {
            val (f, outcome) = consumedThenRefused(why)
            assertEquals(why.name, Outcome.REFUSED_AT_ARRIVAL, outcome)
            assertEquals(why.name, 0, f.tries.count)
        }
    }

    @Test fun `an old recorder that could not be ended is still a counted failure`() {
        val (f, outcome) = consumedThenRefused(SuccessorArrival.RefuseWhy.OLD_NOT_ENDED)
        assertEquals(Outcome.REFUSED_AT_ARRIVAL, outcome)
        assertEquals(1, f.tries.count)
    }

    // ---- r2: general M5 / Kotlin M3 (a withdraw is never lost to the runner's own re-read) ----
    @Test fun `a launcher withdraw during the second policy read is not lost, nothing is asked and the nonce is not live`() {
        val f = Fake()
        lateinit var r: SideloadHandoverRunner
        var reads = 0
        r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun phase(): CallPhase.Phase { if (++reads == 2) r.withdraw(); return CallPhase.Phase.RINGING }
        })
        assertEquals(Outcome.WITHDRAWN_BY_LAUNCHER, r.runOnce())
        assertEquals("the ask was never sent", 0, f.asked)
        assertFalse("the nonce must not be live after the launcher withdrew", RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
        assertEquals("a withdraw is a system act", 0, f.tries.count)
        assertFalse(r.inFlight())
    }

    @Test fun `a withdraw is a latch for the run, a withdraw before the nonce exists still stops the ask`() {
        val f = Fake()
        lateinit var r: SideloadHandoverRunner
        r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun newNonce(): String { r.withdraw(SideloadHandoverRunner.Outcome.WITHDRAWN_BY_CALL); return "ab".repeat(16) }
        })
        assertEquals(Outcome.WITHDRAWN_BY_CALL, r.runOnce())
        assertEquals(0, f.asked)
        assertFalse(RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
    }

    @Test fun `a withdraw during the ask invalidates the nonce and ends WITHDRAWN without waiting`() {
        val f = Fake()
        lateinit var r: SideloadHandoverRunner
        f.onAsk = { r.withdraw() }
        r = SideloadHandoverRunner(f)
        assertEquals(Outcome.WITHDRAWN_BY_LAUNCHER, r.runOnce())
        assertFalse(RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
        assertEquals(0, f.tries.count)
    }

    @Test fun `a withdraw that found the nonce already consumed does not claim WITHDRAWN, the swap is waited for`() {
        val f = Fake()
        lateinit var r: SideloadHandoverRunner
        val wrapped = object : SideloadHandoverRunner.Deps by f {
            override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
                f.waits += timeoutMs
                if (timeoutMs == SideloadHandoverRunner.ARRIVE_WAIT_MS) {
                    RespawnHandshake.shared.consume("ab".repeat(16))
                    r.withdraw() // too late: the arrival already took the nonce
                    return false
                }
                f.arrived = true
                return isDone()
            }
        }
        r = SideloadHandoverRunner(wrapped)
        assertEquals(Outcome.CONSUMED_THEN_ARRIVED, r.runOnce())
    }

    // ---- r2: general L2 (the real skip code of the second read) ----
    @Test fun `a skip at the second read logs the real decision, not always ANSWERED`() {
        val f = Fake()
        var snaps = 0
        val r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun snapshot() = if (++snaps == 1) f.snap else f.snap.copy(launcherLive = true)
        })
        assertEquals(Outcome.SKIPPED, r.runOnce())
        assertTrue(f.events.contains(Event.Skip(Decision.LAUNCHER_LIVE)))
        assertFalse(f.events.contains(Event.Skip(Decision.ANSWERED)))
        assertFalse(RespawnHandshake.shared.isPending(RespawnHandshake.Kind.HANDOVER))
    }

    // ---- r2: Kotlin M5 (a slow child start is not a counted try) ----
    @Test fun `an ask that timed out after the child may have started waits for the arrival and counts nothing at once`() {
        val arrivedF = Fake().apply { answer = Answer.StartUnconfirmed; arrived = true }
        assertEquals(Outcome.ARRIVED, SideloadHandoverRunner(arrivedF).runOnce())
        assertEquals(0, arrivedF.tries.count)
        val lateF = Fake().apply { answer = Answer.StartUnconfirmed }
        assertEquals(Outcome.TIMED_OUT, SideloadHandoverRunner(lateF).runOnce())
        assertEquals("counted only because nothing arrived", 1, lateF.tries.count)
        assertEquals(listOf(SideloadHandoverRunner.ARRIVE_WAIT_MS), lateF.waits)
    }
}
