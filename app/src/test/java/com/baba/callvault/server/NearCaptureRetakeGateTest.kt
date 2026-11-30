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
 * G03 design §5.3 (#390, H5, N1) through the real [NearCapture]: a full quiet streak asks the gate, and no row with another
 * app's capture live or unreadable ever opens a fresh record. The near side is then lost and reported, never rescued by muting
 * the user. The Samsung A17 shape (31 re-takes in 15 s) is the long zero run below.
 */
class NearCaptureRetakeGateTest {

    private class Rec(private val live: AtomicInteger) {
        var released = false
        init { live.incrementAndGet() }
        fun release() { if (!released) { released = true; live.decrementAndGet() } }
    }

    private val live = AtomicInteger(0)
    private val lines = ArrayList<String>()
    private var others: Reading = Reading.None
    private var silenced: Boolean? = null
    private var opened = 0
    private var gateAsks = 0
    private var muteState: Boolean? = false
    private val slot = RecordSlot<Rec> { it.release() }
    private val quiet = QuietMicStreak(15)
    private val muteWatch = MicMuteWatch({ muteState }, pollMs = 20)
    private val modeWatch = CallModeWatch({ 3 }, pollMs = 20)
    private val near = NearCapture(
        slot, quiet, muteWatch, modeWatch, { true }, { it.release() }, { lines += it.render() }, { lines += it.render() },
        otherCaptures = { gateAsks++; others },
    )

    private fun start(): Rec = Rec(live).also { slot.install(it) { true }; modeWatch.sample(0) }

    private fun open(@Suppress("UNUSED_PARAMETER") old: Rec): Rec? { opened++; return Rec(live) }

    private fun chunk(rec: Rec, atMs: Long, allZero: Boolean = true) =
        near.onChunk(rec, allZero, false, atMs, { silenced }, ::open, { }, { null })

    private fun zeros(rec: Rec, from: Long, count: Int) = (0 until count).map { chunk(rec, from + it * 20L) }

    @Test
    fun `nobody else captures and Android says silenced - the mic is re-taken`() {
        val rec = start(); silenced = true; others = Reading.None
        assertEquals(1, zeros(rec, 100, 15).count { it.kind == NearCapture.Kind.RETOOK })
        assertEquals(0, near.retakeSkipRuns)
    }

    @Test
    fun `nobody else captures and Android will not say - the mic is re-taken`() {
        val rec = start(); silenced = null; others = Reading.None
        assertEquals(1, zeros(rec, 100, 15).count { it.kind == NearCapture.Kind.RETOOK })
    }

    @Test
    fun `another app capturing the plain MIC is never re-taken from, whatever Android says of our record`() {
        for (flag in listOf(true, false, null)) {
            val rec = start(); silenced = flag; others = Reading.Live(10304, VoipCallCandidates.SOURCE_MIC)
            val before = opened
            assertTrue("flag $flag", zeros(rec, 100, 90).all { it.kind == NearCapture.Kind.IDLE })
            assertEquals("flag $flag", before, opened)
            assertFalse(rec.released)
            slot.take()
        }
    }

    @Test
    fun `unreadable other captures are never re-taken from`() {
        val rec = start(); silenced = true; others = Reading.Unread
        assertTrue(zeros(rec, 100, 90).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
        assertTrue(lines.toString(), lines.any { it.contains("other captures could not be read") })
    }

    @Test
    fun `a gate that throws is unread, never a re-take`() {
        val boom = NearCapture(
            slot, quiet, muteWatch, modeWatch, { true }, { it.release() }, { lines += it.render() }, { lines += it.render() },
            otherCaptures = { throw IllegalStateException("binder died") },
        )
        val rec = start(); silenced = true
        val results = (0 until 30).map { boom.onChunk(rec, true, false, 100L + it * 20, { silenced }, ::open, { }, { null }) }
        assertTrue(results.all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
    }

    @Test
    fun `a long zero run counts and says one run, not one per streak (the Samsung A17 shape)`() {
        val rec = start(); silenced = null; others = Reading.Live(10304, VoipCallCandidates.SOURCE_MIC)
        zeros(rec, 100, 15 * 20)
        assertEquals(1, near.retakeSkipRuns)
        assertEquals(1, lines.count { it.contains("re-take skipped") })
        assertTrue("the gate is asked again every streak", gateAsks >= 20)
        assertEquals(0, opened)
    }

    @Test
    fun `a new zero run after sound is a new run`() {
        val rec = start(); silenced = null; others = Reading.Live(10304, VoipCallCandidates.SOURCE_MIC)
        zeros(rec, 100, 30)
        chunk(rec, 1_000, allZero = false)
        zeros(rec, 1_100, 30)
        assertEquals(2, near.retakeSkipRuns)
    }

    @Test
    fun `the summary names the cases and the last other capture, and is empty until a skip`() {
        val rec = start(); silenced = null
        assertEquals("", near.retakeSkipNote())
        others = Reading.Unread
        zeros(rec, 100, 15)
        chunk(rec, 1_000, allZero = false)
        others = Reading.Live(10304, VoipCallCandidates.SOURCE_MIC)
        zeros(rec, 1_100, 15)
        val note = near.retakeSkipNote()
        assertEquals(
            "VoIP near re-takes skipped: 2 quiet runs (1 while another app captured, 1 while other captures were unreadable); " +
                "the call app keeps its mic; last other capture: uid 10304 audio source 1",
            note,
        )
    }

    @Test
    fun `an unreadable-only summary says none was read`() {
        val rec = start(); silenced = null; others = Reading.Unread
        zeros(rec, 100, 15)
        assertTrue(near.retakeSkipNote().endsWith("last other capture: none read"))
    }

    @Test
    fun `a stale mute whose call app capture is live is no longer re-taken (the gate is every re-take)`() {
        // The #412 stale-mute rescue needs the call app's own capture live; under N1 that is exactly "another app holds the mic".
        muteState = true
        muteWatch.sample(0)
        val rec = start(); silenced = true; others = Reading.Live(10304, VoipCallCandidates.SOURCE_VOICE_COMMUNICATION)
        assertTrue(zeros(rec, 100, 60).all { it.kind == NearCapture.Kind.IDLE })
        assertEquals(0, opened)
    }

    @Test
    fun `the call app ending its capture mid-run lets the next streak re-take`() {
        val rec = start(); silenced = true; others = Reading.Live(10304, VoipCallCandidates.SOURCE_MIC)
        zeros(rec, 100, 15)
        assertEquals(0, opened)
        others = Reading.None
        assertEquals(1, zeros(rec, 1_000, 15).count { it.kind == NearCapture.Kind.RETOOK })
        assertEquals(1, opened)
    }

    @Test
    fun `no re-take path of the session is built without the gate`() {
        val src = java.io.File("src/main/java/com/baba/callvault/server/VoipCaptureSession.kt").readText()
        assertTrue(src.contains("otherCaptures = otherCaptureProbe::reading"))
        assertTrue(src.contains("nearCapture.retakeSkipNote()"))
    }
}
