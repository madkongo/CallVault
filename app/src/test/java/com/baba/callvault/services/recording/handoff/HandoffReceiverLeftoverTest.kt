/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import android.os.IBinder
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffReceiverLeftoverTest {
    @After fun reset() { HandoffReceiver.setHeldForTest(null, 0, false) }

    @Test
    fun a_leftover_proxy_of_a_finished_session_is_released_and_named() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = false)
        val said = HandoffReceiver.releaseLeftover(callActive = false, nowMs = 96_000).note
        assertTrue(said!!, said.contains("95 s") && said.contains("released"))
        assertNull("nothing left to release the second time", HandoffReceiver.releaseLeftover(callActive = false).note)
    }

    @Test
    fun a_live_session_with_no_call_signal_is_stopped_by_its_own_stop_and_reported_clean() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = true)
        val out = HandoffReceiver.releaseLeftover(callActive = false, nowMs = 96_000)
        assertTrue(out.note!!, out.note!!.contains("stopped") && out.note!!.contains("95 s"))
        assertFalse(out.captureStillRunning)
        assertFalse("it no longer holds anything", HandoffReceiver.isLive)
    }

    @Test
    fun a_stop_that_cannot_finish_the_encoder_leaves_the_capture_reported_as_still_running() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = true)
        val stuck = Thread { try { Thread.sleep(60_000) } catch (_: InterruptedException) {} }.apply { isDaemon = true; start() }
        HandoffReceiver.setEncodeThreadForTest(stuck)
        try {
            val out = HandoffReceiver.releaseLeftover(callActive = false, stopJoinMs = 50, stopGraceMs = 50)
            assertTrue(out.captureStillRunning)
            assertTrue(out.note!!, out.note!!.contains("did not finish"))
        } finally {
            stuck.interrupt()
            HandoffReceiver.setEncodeThreadForTest(null)
        }
    }

    @Test
    fun a_session_that_changed_between_the_decision_and_the_release_is_left_alone() {
        val first = mockk<IBinder>(relaxed = true)
        HandoffReceiver.setHeldForTest(first, sinceMs = 1_000, live = false)
        val out = HandoffReceiver.releaseLeftover(callActive = false, betweenDecisionAndAct = {
            // A new call begins and its capture arrives in that moment.
            HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 2_000, live = true)
        })
        assertTrue(out.note!!, out.note!!.contains("changed"))
        assertFalse(out.captureStillRunning)
        assertTrue("the new capture is untouched", HandoffReceiver.isLive)
    }

    @Test
    fun a_call_signal_keeps_even_a_finished_looking_leftover() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = false)
        assertTrue(HandoffReceiver.releaseLeftover(callActive = true).note!!.contains("left alone"))
    }

    @Test
    fun a_stop_for_another_session_than_the_one_decided_on_is_refused_and_marks_nothing() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = true)
        val seen = HandoffReceiver.currentSession
        HandoffReceiver.bumpSessionForTest() // a new call begins
        assertNull(HandoffReceiver.stopIfSession(seen, 50, 50))
        assertFalse("the new session was not told to stop", HandoffReceiver.isStopping)
        assertTrue(HandoffReceiver.isLive)
    }

    @Test
    fun the_stale_live_stop_says_it_stopped_so_its_file_is_handed_over() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = true)
        val out = HandoffReceiver.releaseLeftover(callActive = false, nowMs = 96_000)
        assertTrue(out.stoppedStaleLive)
    }
    /** BabApps #484 R3B: the heal logs the typed line, so on every path it must read exactly what the text note says. */
    private fun assertTypedNoteEqualsText(out: HandoffReceiver.LeftoverResult) {
        assertEquals(out.note, out.noteLine!!.render())
    }

    @Test
    fun the_typed_note_reads_the_same_bytes_as_the_text_note_on_every_path() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = false)
        assertTypedNoteEqualsText(HandoffReceiver.releaseLeftover(callActive = false, nowMs = 96_000))
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 0, live = false)
        assertTypedNoteEqualsText(HandoffReceiver.releaseLeftover(callActive = false, nowMs = 96_000))
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = true)
        assertTypedNoteEqualsText(HandoffReceiver.releaseLeftover(callActive = false, nowMs = 96_000))
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = false)
        assertTypedNoteEqualsText(HandoffReceiver.releaseLeftover(callActive = true))
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = false)
        assertTypedNoteEqualsText(HandoffReceiver.releaseLeftover(callActive = false, betweenDecisionAndAct = {
            HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 2_000, live = true)
        }))
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = true)
        val stuck = Thread { try { Thread.sleep(60_000) } catch (_: InterruptedException) {} }.apply { isDaemon = true; start() }
        HandoffReceiver.setEncodeThreadForTest(stuck)
        try {
            assertTypedNoteEqualsText(HandoffReceiver.releaseLeftover(callActive = false, stopJoinMs = 50, stopGraceMs = 50))
        } finally {
            stuck.interrupt()
            HandoffReceiver.setEncodeThreadForTest(null)
        }
    }

    @Test
    fun nothing_held_has_no_note_and_no_typed_note() {
        val out = HandoffReceiver.releaseLeftover(callActive = false)
        assertNull(out.note)
        assertNull(out.noteLine)
    }
}
