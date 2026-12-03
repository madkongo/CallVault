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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-D2 r2b: R2-M1 (spawn cap), R2-M2 (a withdraw ends the launcher's wait at once). */
class HandoverR2bTest {
    private val nonce = "ab".repeat(16)

    private class Fake : SideloadHandoverRunner.Deps {
        var tries = Tries.none(10, 5L, 1)
        var now = 1_000_000L
        var asked = 0
        val events = mutableListOf<Event>()
        val waits = mutableListOf<Pair<Long, Boolean>>()
        var onAsk: () -> Unit = {}
        var onWait: (Long) -> Unit = {}
        var refusal: SuccessorArrival.RefuseWhy? = null
        var ended = false
        override fun snapshot() = SideloadHandoverRunner.Snapshot(true, false, false, true, "/new/base.apk", "/old/base.apk", false, 10, 5L)
        override fun loadTries(stalePid: Int, staleStartTicks: Long) = tries.forDaemon(stalePid, staleStartTicks, 1)
        override fun saveTries(t: Tries) { tries = t }
        override fun phase() = CallPhase.Phase.RINGING
        override fun staleBusy(): Boolean? = false
        override fun newNonce() = "ab".repeat(16)
        override fun ask(installedApk: String, nonce: String): Answer { asked++; onAsk(); return Answer.Started }
        override fun successorArrived() = false
        override fun arrivalRefusal(nonce: String) = refusal
        override fun arrivalEnded(nonce: String) = ended
        override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
            waits += timeoutMs to cancelled()
            onWait(timeoutMs)
            return !cancelled() && isDone()
        }
        override fun nowElapsed() = now
        override fun writeMark(stage: SideloadHandoverRunner.Stage) = Unit
        override fun log(event: Event) { events += event }
    }

    @After fun reset() { RespawnHandshake.shared.cancel(RespawnHandshake.Kind.HANDOVER); SideloadHandover.install(null) }

    // ---- R2-M1 ----
    private val ok = SideloadHandoverPolicy.Inputs(
        true, false, false, true, "/data/app/x-2/base.apk", "/data/app/x-1/base.apk", CallPhase.Phase.NONE, false, false, Tries.none(10, 5L, 1), 1_000_000L,
    )

    @Test fun `six spawns give up for this stale recorder, whatever their outcome`() {
        val six = ok.copy(tries = ok.tries.copy(spawns = 6, lastSpawnElapsed = 1L))
        assertEquals(Decision.GAVE_UP, SideloadHandoverPolicy.decide(six) { false })
        assertEquals(Decision.RUN, SideloadHandoverPolicy.decide(ok.copy(tries = ok.tries.copy(spawns = 5, lastSpawnElapsed = 1L))) { false })
    }

    @Test fun `a spawn less than 60 s ago backs off even when it was never counted`() {
        assertEquals(Decision.BACKING_OFF, SideloadHandoverPolicy.decide(ok.copy(tries = ok.tries.copy(spawns = 1, lastSpawnElapsed = ok.nowElapsed - 30_000L))) { false })
        assertEquals(Decision.RUN, SideloadHandoverPolicy.decide(ok.copy(tries = ok.tries.copy(spawns = 1, lastSpawnElapsed = ok.nowElapsed - 61_000L))) { false })
    }

    @Test fun `a refusal that repeats on every tick stops at 6 spawns and says so once`() {
        val f = Fake()
        val r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
                RespawnHandshake.shared.consume(nonce)                        // the arrival consumed it ...
                f.refusal = SuccessorArrival.RefuseWhy.CALL_ANSWERED         // ... and refused, every time
                return false
            }
        })
        repeat(12) { r.runOnce(); f.now += SideloadHandoverPolicy.MIN_GAP_MS + 1 }
        assertEquals(6, f.asked)
        assertEquals("never counted as a failed try", 0, f.tries.count)
        assertEquals(6, f.tries.spawns)
        assertEquals(1, f.events.count { it == Event.GaveUp })
        assertTrue(f.events.contains(Event.Skip(Decision.GAVE_UP)))
    }

    @Test fun `two ticks inside 60 s spawn once`() {
        val f = Fake()
        val r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
                RespawnHandshake.shared.consume(nonce); f.refusal = SuccessorArrival.RefuseWhy.RECORDING_RUNNING; return false
            }
        })
        r.runOnce(); f.now += 30_000L; r.runOnce()
        assertEquals(1, f.asked)
    }

    // ---- R2-M2 ----
    @Test fun `a withdraw that cancelled the nonce ends inFlight at once, before the runner notices`() {
        val f = Fake()
        lateinit var r: SideloadHandoverRunner
        var inFlightAfterWithdraw: Boolean? = null
        f.onAsk = { r.withdraw(Outcome.WITHDRAWN_BY_CALL); inFlightAfterWithdraw = r.inFlight() }
        r = SideloadHandoverRunner(f)
        assertEquals(Outcome.WITHDRAWN_BY_CALL, r.runOnce())
        assertEquals(false, inFlightAfterWithdraw)
    }

    @Test fun `an arrival that ended without arming ends the wait at once and is counted`() {
        val f = Fake()
        f.onWait = { if (it == SideloadHandoverRunner.ARRIVE_WAIT_MS) { RespawnHandshake.shared.consume(nonce); f.ended = true } }
        val outcome = SideloadHandoverRunner(f).runOnce()
        assertEquals(Outcome.CONSUMED_NOT_ARRIVED, outcome)
        assertTrue("the swap wait was cancelled on entry, it did not run 5 s", f.waits.last().second || f.waits.size == 1)
        assertEquals(1, f.tries.count)
    }

    @Test fun `the provider notes the end of a hand-over arrival in a finally`() {
        val text = listOf("app/src/main/java/com/baba/callvault/server/RecorderBinderProvider.kt", "src/main/java/com/baba/callvault/server/RecorderBinderProvider.kt")
            .map { java.io.File(it) }.first { it.exists() }.readText()
        assertTrue(text.contains("SideloadHandover.noteArrivalEnded(arrivalNonce)"))
    }

    @Test fun `an answered carrier call's bring-up that withdrew the hand-over does not wait for it`() {
        val pool = Executors.newSingleThreadExecutor()
        val inWait = CountDownLatch(1)
        val f = Fake()
        val r = SideloadHandoverRunner(object : SideloadHandoverRunner.Deps by f {
            override fun waitUntil(timeoutMs: Long, cancelled: () -> Boolean, isDone: () -> Boolean): Boolean {
                inWait.countDown()
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                while (!cancelled() && System.nanoTime() < end) Thread.sleep(5)
                return false
            }
        })
        SideloadHandover.install(r)
        val pass = pool.submit<Outcome> { r.runOnce() }
        try {
            assertTrue(inWait.await(5, TimeUnit.SECONDS))
            assertTrue(r.inFlight())
            // The call is answered: the bring-up withdraws, then the launcher's wait looks.
            assertTrue(SideloadHandover.onCallBringUp { CallPhase.Phase.ANSWERED })
            var t = 0L
            var slept = 0L
            val result = HandoverWait.await(SideloadHandover::inFlight, { false }, { false }, { t }, { t += it; slept += it })
            assertEquals(HandoverWait.Result.NONE, result)
            assertTrue("waited $slept ms", slept < 500L)
        } finally {
            pass.cancel(true); pool.shutdownNow()
        }
    }
}
