/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.CallStartSerials
import com.baba.callvault.services.recording.CarrierRecorderWait.Line
import com.baba.callvault.services.recording.CarrierRecorderWait.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3-G06 §2.8 / §8: the carrier wait, on a fake clock. It reads only RFS's own session (the budget, a STANDBY) and the call-state
 * read it is given: no CallMonitorService, no listener stream (R3-H1), so it behaves the same 10 minutes after boot.
 */
class CarrierRecorderWaitTest {

    private var now = 100_000L
    private val serials = CallStartSerials()
    private val budget = serials.onAcceptedStart(now)
    private var line: (Long) -> Line = { Line.OFFHOOK }
    private var up: (Long) -> Boolean = { false }
    private var gate: () -> CarrierRecorderWait.GateBlock? = { null }
    private var announced = false
    private var connected = false
    private val attemptsAt = mutableListOf<Long>()
    private val waiting = mutableListOf<Boolean>()

    private fun wait() = CarrierRecorderWait(
        budget = budget,
        line = { line(now) },
        newCallAnnounced = { announced },
        bringUp = { b -> attemptsAt += now; assertEquals(budget.serial, b.serial); up(now) },
        connected = { connected },
        nudged = { false },
        gate = { gate() },
        clock = { now },
        sleep = { now += it },
        log = {},
        onWaiting = { waiting += it },
    )

    @Test
    fun `not entered unless the call state reads off-hook now`() {
        for (l in listOf(Line.IDLE, Line.RINGING, Line.UNREAD)) {
            line = { l }
            assertTrue(wait().awaitRecorder() is Outcome.NotEntered)
        }
        assertTrue("never entered, never marked waiting", waiting.isEmpty())
    }

    @Test
    fun `not entered for a start that already ended`() {
        serials.onStop()
        assertTrue(wait().awaitRecorder() is Outcome.NotEntered)
    }

    @Test
    fun `the recorder coming back while the call is up starts late`() {
        up = { t -> t >= 100_000L + 20_000L }
        val o = wait().awaitRecorder()
        assertTrue(o is Outcome.Recovered)
        assertEquals(2, (o as Outcome.Recovered).attempts)
        assertEquals(listOf(true, false), waiting)
    }

    @Test
    fun `retries at once, then +20, +40, +80 s, then every 120 s`() {
        line = { t -> if (t < 100_000L + 400_000L) Line.OFFHOOK else Line.IDLE }
        wait().awaitRecorder()
        val gaps = attemptsAt.zipWithNext { a, b -> b - a }
        assertEquals(100_000L, attemptsAt.first())
        assertEquals(listOf(20_000L, 40_000L, 80_000L, 120_000L, 120_000L), gaps.take(5))
    }

    @Test
    fun `a STOP ends it within a turn`() {
        up = { t -> if (t >= 100_000L + 1_000L) serials.onStop(); false }
        val o = wait().awaitRecorder()
        assertTrue(o is Outcome.Ended)
        assertEquals("a STOP arrived", (o as Outcome.Ended).reason)
    }

    @Test
    fun `a newer START ends it`() {
        line = { t -> if (t >= 100_500L) serials.onAcceptedStart(t).let { Line.OFFHOOK } else Line.OFFHOOK }
        val o = wait().awaitRecorder() as Outcome.Ended
        assertEquals("a newer START was accepted", o.reason)
    }

    @Test
    fun `a STANDBY for a new call ends it`() {
        line = { t -> if (t >= 101_000L) announced = true; Line.OFFHOOK }
        assertEquals("a new call was announced", (wait().awaitRecorder() as Outcome.Ended).reason)
    }

    @Test
    fun `one IDLE read does not end it, two at least 1 s apart do`() {
        // A single IDLE blip at one turn, then off-hook again, then the recorder comes up.
        line = { t -> if (t == 100_000L + 2 * CarrierRecorderWait.TURN_MS) Line.IDLE else Line.OFFHOOK }
        up = { t -> t >= 120_000L }
        assertTrue(wait().awaitRecorder() is Outcome.Recovered)
        now = 100_000L
        attemptsAt.clear()
        line = { t -> if (t >= 105_000L) Line.IDLE else Line.OFFHOOK }
        up = { false }
        val o = wait().awaitRecorder() as Outcome.Ended
        assertEquals("the call is over", o.reason)
        assertTrue(o.waitedMs >= 5_000L + CarrierRecorderWait.IDLE_DEBOUNCE_MS)
    }

    @Test
    fun `RINGING (a waiting call) keeps waiting, it never ends the wait`() {
        line = { t -> if (t in 101_000L..130_000L) Line.RINGING else Line.OFFHOOK }
        up = { t -> t >= 140_000L }
        assertTrue(wait().awaitRecorder() is Outcome.Recovered)
    }

    @Test
    fun `ten minutes of unreadable call state end it`() {
        line = { t -> if (t > 100_000L) Line.UNREAD else Line.OFFHOOK }
        val o = wait().awaitRecorder() as Outcome.Ended
        assertEquals("the call state was unreadable for 10 min", o.reason)
    }

    @Test
    fun `no late start while the gate is shut (app-call recording, app call, no managed call)`() {
        up = { true }
        var shut = true
        gate = { if (shut) CarrierRecorderWait.GateBlock.APP_CALL_RECORDED else null }
        line = { t -> if (t >= 100_000L + 200_000L) Line.IDLE else Line.OFFHOOK }
        val o = wait().awaitRecorder()
        assertTrue("never started late while shut", o is Outcome.Ended)
        assertTrue(attemptsAt.size >= 3)
    }

    @Test
    fun `RINGING at the gate holds the late start only until it ends - the start follows within one turn, not at the next retry`() {
        up = { true }
        connected = true
        var reads = 0
        line = { t -> reads++; if (reads > 1 && t < 103_000L) Line.RINGING else Line.OFFHOOK }
        val o = wait().awaitRecorder() as Outcome.Recovered
        assertEquals("no second attempt was needed", 1, o.attempts)
        assertTrue("started within a gate re-read of the ringing's end, waited ${o.waitedMs}", o.waitedMs in 3_000L..3_000L + CarrierRecorderWait.GATE_REREAD_MS)
    }

    @Test
    fun `a recorder that goes away while the gate is shut sends the wait back to the retry schedule`() {
        // Attempt 1 at the start: up, but RINGING at the gate. The recorder then disconnects; nothing starts until attempt 2 (+20 s).
        var reads = 0
        line = { reads++; if (reads == 3) Line.RINGING else Line.OFFHOOK }
        val result = CarrierRecorderWait(
            budget = budget, line = { line(now) }, newCallAnnounced = { false },
            bringUp = { attemptsAt += now; true }, connected = { now < 100_100L }, nudged = { false }, gate = { null },
            clock = { now }, sleep = { now += it }, log = {},
        ).awaitRecorder() as Outcome.Recovered
        assertEquals(listOf(100_000L, 120_000L), attemptsAt)
        assertEquals(2, result.attempts)
    }

    @Test
    fun `the recorder connecting triggers an attempt at once`() {
        up = { t -> t >= 105_000L }
        line = { t -> if (t >= 105_000L) connected = true; Line.OFFHOOK }
        val o = wait().awaitRecorder() as Outcome.Recovered
        assertTrue("well before the +20 s retry", o.waitedMs < 6_000L)
    }

    @Test
    fun `R2-L2 - a shut gate is re-read about once a second, not four times`() {
        up = { true }
        connected = true
        var gateReads = 0
        gate = { gateReads++; CarrierRecorderWait.GateBlock.APP_CALL_RECORDED }
        line = { t -> if (t >= 100_000L + 10_000L) Line.IDLE else Line.OFFHOOK }
        wait().awaitRecorder()
        assertTrue("$gateReads gate reads in about 11 s", gateReads <= 14)
    }
}
