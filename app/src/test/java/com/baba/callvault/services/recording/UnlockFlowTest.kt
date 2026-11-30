/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G13 §2.1 (API 30): the unlock step's decision, through the same class the activity runs. */
class UnlockFlowTest {

    private val stop = RecordingForegroundService.ACTION_STOP_RECORDING
    private val voipPause = DaemonKeepAliveService.ACTION_VOIP_PAUSE

    private class Harness(
        var reading: LockReading,
        var canAsk: Boolean = true,
        var sendFailure: Throwable? = null,
    ) {
        val sent = mutableListOf<String>()
        val reports = mutableListOf<Pair<LockKind, UnlockOutcome>>()
        var noKeyguard = 0
        var sendFailed = 0
        var finished = 0
        var asked = 0
        var clock = 0L
        val armed = mutableListOf<Pair<Long, () -> Unit>>()
        lateinit var ok: () -> Unit
        lateinit var cancelled: () -> Unit
        lateinit var error: () -> Unit

        val flow = UnlockFlow(
            reading = { reading },
            requestUnlock = { o, c, e -> asked++; ok = o; cancelled = c; error = e; canAsk },
            send = { sent += it; sendFailure },
            report = { k, o -> reports += k to o },
            noKeyguard = { noKeyguard++ },
            sendFailed = { _, _ -> sendFailed++ },
            finish = { finished++ },
            now = { clock },
            armTimeout = { d, r -> armed += d to r },
        )
    }

    @Test
    fun `an unlocked phone sends the action at once and never asks for the unlock`() {
        val h = Harness(LockReading.UNLOCKED)
        assertTrue(h.flow.start(stop))
        assertEquals(listOf(stop), h.sent)
        assertEquals(0, h.asked)
        assertEquals(listOf(LockKind.STOP to UnlockOutcome.ALREADY_UNLOCKED), h.reports)
        assertEquals(1, h.finished)
    }

    @Test
    fun `a locked phone sends nothing until the unlock succeeds, then sends once`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(voipPause)
        assertEquals(1, h.asked)
        assertTrue(h.sent.isEmpty())
        assertEquals(0, h.finished)
        h.ok()
        assertEquals(listOf(voipPause), h.sent)
        assertEquals(listOf(LockKind.PAUSE to UnlockOutcome.DONE), h.reports)
        assertEquals(1, h.finished)
    }

    @Test
    fun `a cancelled unlock sends nothing, so nothing is stopped`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        h.cancelled()
        assertTrue(h.sent.isEmpty())
        assertEquals(listOf(LockKind.STOP to UnlockOutcome.CANCELLED), h.reports)
        assertEquals(1, h.finished)
    }

    @Test
    fun `an unlock error sends nothing`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        h.error()
        assertTrue(h.sent.isEmpty())
        assertEquals(listOf(LockKind.STOP to UnlockOutcome.ERROR), h.reports)
        assertEquals(1, h.finished)
    }

    @Test
    fun `an unreadable lock is asked for like a locked one`() {
        val h = Harness(LockReading.UNKNOWN)
        h.flow.start(stop)
        assertEquals(1, h.asked)
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `a phone that cannot ask for the unlock sends nothing and says so`() {
        val h = Harness(LockReading.LOCKED, canAsk = false)
        h.flow.start(stop)
        assertTrue(h.sent.isEmpty())
        assertEquals(1, h.noKeyguard)
        assertEquals(1, h.finished)
    }

    @Test
    fun `two answers from the unlock screen send once`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        h.ok()
        h.cancelled()
        h.ok()
        assertEquals(1, h.sent.size)
        assertEquals(1, h.finished)
    }

    @Test
    fun `a send that throws is told and never reported as done`() {
        val h = Harness(LockReading.LOCKED, sendFailure = IllegalStateException("x"))
        h.flow.start(stop)
        h.ok()
        assertEquals(1, h.sendFailed)
        assertTrue(h.reports.isEmpty())
        assertEquals(1, h.finished)
    }

    @Test
    fun `an activity that goes away with no answer sends nothing, and a late answer after that sends nothing`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        h.flow.abandoned(stop)
        h.ok()
        assertTrue(h.sent.isEmpty())
        assertEquals(listOf(LockKind.STOP to UnlockOutcome.CANCELLED), h.reports)
    }

    @Test
    fun `an action outside the six is refused before anything is read`() {
        val h = Harness(LockReading.UNLOCKED)
        assertEquals(false, h.flow.start("com.baba.callvault.MANUAL_START"))
        assertEquals(false, h.flow.start(null))
        assertTrue(h.sent.isEmpty())
        assertEquals(0, h.asked)
    }

    @Test
    fun `the unlock request is armed for the 60 second limit when the unlock is asked for`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        assertEquals(listOf(UnlockFlow.MAX_WAIT_MS), h.armed.map { it.first })
        assertEquals(60_000L, UnlockFlow.MAX_WAIT_MS)
    }

    @Test
    fun `an unlocked phone arms no timer`() {
        val h = Harness(LockReading.UNLOCKED)
        h.flow.start(stop)
        assertTrue(h.armed.isEmpty())
    }

    @Test
    fun `the limit ends the request once with nothing sent`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        h.clock = UnlockFlow.MAX_WAIT_MS
        h.armed.single().second()
        assertTrue(h.sent.isEmpty())
        assertEquals(listOf(LockKind.STOP to UnlockOutcome.TIMED_OUT), h.reports)
        assertEquals(1, h.finished)
        h.armed.single().second()
        assertEquals(1, h.finished)
        assertEquals(1, h.reports.size)
    }

    @Test
    fun `a success that arrives after the limit fired sends nothing`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        h.clock = UnlockFlow.MAX_WAIT_MS
        h.armed.single().second()
        h.clock = 3 * 60 * 60 * 1000L
        h.ok()
        assertTrue(h.sent.isEmpty())
        assertEquals(listOf(LockKind.STOP to UnlockOutcome.TIMED_OUT), h.reports)
        assertEquals(1, h.finished)
    }

    @Test
    fun `a success later than the limit is refused and written down even if the timer never ran`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        h.clock = UnlockFlow.MAX_WAIT_MS + 1
        h.ok()
        assertTrue(h.sent.isEmpty())
        assertEquals(listOf(LockKind.STOP to UnlockOutcome.TOO_LATE), h.reports)
        assertEquals(1, h.finished)
    }

    @Test
    fun `a success at the limit still sends`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        h.clock = UnlockFlow.MAX_WAIT_MS
        h.ok()
        assertEquals(listOf(stop), h.sent)
    }

    @Test
    fun `the limit after a success does nothing more`() {
        val h = Harness(LockReading.LOCKED)
        h.flow.start(stop)
        h.ok()
        h.armed.single().second()
        assertEquals(1, h.finished)
        assertEquals(1, h.reports.size)
    }
}
