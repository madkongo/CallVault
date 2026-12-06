/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.OtherCaptures.Reading
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #522 through the real [NearCapture]: with the accessibility-uid list confirmed ON the 2.5.1 rule is back (a full streak of zeros is
 * re-taken, muted or not, while the call app captures); without it the 2.5.2 gate holds. A re-take that cannot be checked afterwards is never made.
 */
class NearCaptureA11yTest {

    private class Rec(private val live: AtomicInteger) {
        var released = false
        init { live.incrementAndGet() }
        fun release() { if (!released) { released = true; live.decrementAndGet() } }
    }

    private class FakeA11y(var on: Boolean = true) : A11yNear {
        val asked = ArrayList<A11yWord>()
        override var retakesStopped = false
        var known = true
        override val callUidKnown: Boolean get() = known
        override fun confirmOn(why: A11yWord): Boolean { asked += why; return on }
    }

    private val live = AtomicInteger(0)
    private var others: Reading = Reading.Live(10417, VoipCallCandidates.SOURCE_VOICE_COMMUNICATION)
    private var silenced: Boolean? = false
    private var opened = 0
    private var muteState: Boolean? = false
    private val a11y = FakeA11y()
    private val slot = RecordSlot<Rec> { it.release() }
    private val muteWatch = MicMuteWatch({ muteState }, pollMs = 20)
    private val modeWatch = CallModeWatch({ 3 }, pollMs = 20)
    private val near = NearCapture(
        slot, QuietMicStreak(15), muteWatch, modeWatch, { true }, { it.release() }, { }, { },
        otherCaptures = { others }, a11y = a11y,
    )

    private fun start(): Rec = Rec(live).also { slot.install(it) { true }; modeWatch.sample(0) }
    private fun open(@Suppress("UNUSED_PARAMETER") old: Rec): Rec? { opened++; return Rec(live) }
    private fun chunk(rec: Rec, atMs: Long, force: Boolean = false, zero: Boolean = true, paused: Boolean = false) =
        near.onChunk(rec, zero, paused, atMs, { silenced }, ::open, { }, { null }, forceRetake = force)
    private fun zeros(rec: Rec, from: Long, count: Int) = (0 until count).map { chunk(rec, from + it * 20L) }

    @Test fun `list ON - a full streak is re-taken while the call app captures, Android not saying silenced`() {
        val rec = start()
        assertEquals(1, zeros(rec, 100, 15).count { it.kind == NearCapture.Kind.RETOOK })
        assertEquals(1, opened)
    }

    @Test fun `list ON - a full streak under a mute is re-taken too (the 2_5_1 rule)`() {
        muteState = true
        val rec = start()
        assertEquals(1, zeros(rec, 100, 15).count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test fun `list NOT on - today's gate holds, nothing is re-taken while the call app captures`() {
        a11y.on = false
        val rec = start()
        assertTrue(zeros(rec, 100, 90).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
    }

    @Test fun `list ON but the other captures cannot be read - no re-take, the check could not run`() {
        others = Reading.Unread
        val rec = start()
        assertTrue(zeros(rec, 100, 90).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
    }

    @Test fun `the list is asked only when a streak asks, and the routine question is the cached one`() {
        val rec = start()
        zeros(rec, 100, 14)
        assertTrue(a11y.asked.isEmpty())
        zeros(rec, 400, 1)
        assertEquals(listOf(A11yWord.BEFORE_RETAKE), a11y.asked)
    }

    @Test fun `Android saying our near is silenced makes the question evidence, not the cached one`() {
        silenced = true
        val rec = start()
        zeros(rec, 100, 15)
        assertEquals(A11yWord.NEAR_SILENCED, a11y.asked.single())
    }

    @Test fun `two seconds of exact zeros while not muted is evidence when Android does not say silenced`() {
        silenced = null
        val rec = start()
        (0 until 110).forEach { chunk(rec, 100L + it * 20) } // the streak at 105 chunks lands past 2_000 ms of zeros
        assertTrue(a11y.asked.toString(), A11yWord.ZERO_RUN in a11y.asked)
    }

    @Test fun `a mute restarts the exact-zero run, so a muted mic is never zero-run evidence`() {
        silenced = null; muteState = true
        val rec = start()
        (0 until 150).forEach { chunk(rec, 100L + it * 20) }
        assertFalse(a11y.asked.toString(), A11yWord.ZERO_RUN in a11y.asked)
    }

    @Test fun `a forced re-take needs no streak, but needs the list`() {
        val rec = start()
        assertEquals(NearCapture.Kind.RETOOK, chunk(rec, 100, force = true, zero = false).kind)
        a11y.on = false
        val rec2 = start()
        assertEquals(NearCapture.Kind.IDLE, chunk(rec2, 200, force = true, zero = false).kind)
    }

    @Test fun `once the guard gave up nothing is re-taken, forced or not`() {
        a11y.retakesStopped = true
        val rec = start()
        assertTrue(zeros(rec, 100, 90).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(NearCapture.Kind.IDLE, chunk(rec, 3_000, force = true).kind)
        assertEquals(0, opened)
    }

    @Test fun `with an unknown call uid the plain rule never applies and the no-list gate decides`() {
        a11y.known = false
        val rec = start()
        // The forced request needs the plain rule: without the uid it is not made, and the list is not even asked.
        assertEquals(NearCapture.Kind.IDLE, chunk(rec, 100, force = true, zero = false).kind)
        assertTrue(a11y.asked.isEmpty())
        // A zero streak falls back to the gate: another app live blocks it.
        assertTrue(zeros(rec, 200, 120).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
    }

    @Test fun `a forced re-take does not happen while paused`() {
        val rec = start()
        assertEquals(NearCapture.Kind.IDLE, chunk(rec, 100, force = true, zero = false, paused = true).kind)
        assertEquals(0, opened)
        // The request is the caller's to keep: asked again once not paused, it is made.
        assertEquals(NearCapture.Kind.RETOOK, chunk(rec, 200, force = true, zero = false).kind)
    }
}
