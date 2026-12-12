/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.SharedStateReset
import com.baba.callvault.utils.SetupJournal
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G05-D r1: the keep-alive's three seams around the probe, driven without the service. The hand-off of the retire to the rebind says
 * so (always on) when the rebind did not start; the tick guard allows one probe in flight in Shizuku mode; a worker that throws is
 * told once per down period and frees the guard. Lines are read from the real journal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuProbeHooksTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun fresh() {
        SharedStateReset.resetAll()
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    @After
    fun clean() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
        SharedStateReset.resetAll()
    }

    private fun journal(): String = SetupJournal.readForReport().orEmpty()

    private fun count(text: String): Int = journal().lines().count { it.contains(text) }

    private val rebindWords = SetupLines.PROBE_REBIND_NOT_STARTED.text.substringBefore("{}")
    private val workerWords = SetupLines.PROBE_WORKER_FAILED.text.substringBefore("{}")

    // ---- the retire's hand-off to the rebind ----

    @Test
    fun a_rebind_that_starts_is_one_attempt_and_says_nothing() {
        val forces = mutableListOf<Boolean>()

        RetireRebind.run { forces += it; RebindStart.STARTED }

        assertEquals(listOf(false), forces)
        assertEquals(0, count(rebindWords))
    }

    @Test
    fun a_gate_that_refuses_the_paced_rebind_gets_one_forced_attempt() {
        val forces = mutableListOf<Boolean>()

        RetireRebind.run { forces += it; if (it) RebindStart.STARTED else RebindStart.GATE_REFUSED }

        assertEquals(listOf(false, true), forces)
        assertEquals(0, count(rebindWords))
    }

    @Test
    fun a_gate_that_refuses_both_is_told_in_the_always_on_log() {
        val forces = mutableListOf<Boolean>()

        RetireRebind.run { forces += it; RebindStart.GATE_REFUSED }

        assertEquals(listOf(false, true), forces)
        assertEquals(1, count(rebindWords))
    }

    @Test
    fun shizuku_not_ready_is_told_and_not_forced() {
        val forces = mutableListOf<Boolean>()

        RetireRebind.run { forces += it; RebindStart.SHIZUKU_NOT_READY }

        assertEquals(listOf(false), forces)
        assertEquals(1, count(rebindWords))
    }

    @Test
    fun a_destroyed_service_is_told() {
        RetireRebind.run { RebindStart.SERVICE_DESTROYED }

        assertEquals(1, count(rebindWords))
    }

    @Test
    fun a_rebind_that_could_not_even_be_posted_is_told() {
        RetireRebind.reportNotStarted(RebindStart.SERVICE_DESTROYED)

        assertEquals(1, count(rebindWords))
    }

    // ---- the tick guard ----

    @Test
    fun the_guard_lets_one_probe_through_in_shizuku_mode_and_frees_after_the_run() {
        val tick = ShizukuProbeTick(ShizukuHostProbe())

        assertTrue(tick.tryBegin(alive = true, usesAdb = false, hasHost = true))
        assertFalse(tick.tryBegin(alive = true, usesAdb = false, hasHost = true))
        tick.run(FakeProbeEnv().apply { trip = ProbeTrip.Answered(false) }, fakeHost())
        assertTrue(tick.tryBegin(alive = true, usesAdb = false, hasHost = true))
    }

    @Test
    fun the_guard_stops_a_probe_when_the_host_is_down_in_adb_mode_or_unheld_and_does_not_take_the_slot() {
        val tick = ShizukuProbeTick(ShizukuHostProbe())

        assertFalse(tick.tryBegin(alive = false, usesAdb = false, hasHost = true))
        assertFalse(tick.tryBegin(alive = true, usesAdb = true, hasHost = true))
        assertFalse(tick.tryBegin(alive = true, usesAdb = false, hasHost = false))
        assertTrue(tick.tryBegin(alive = true, usesAdb = false, hasHost = true))
    }

    @Test
    fun a_probe_that_could_not_be_posted_gives_the_slot_back() {
        val tick = ShizukuProbeTick(ShizukuHostProbe())
        assertTrue(tick.tryBegin(alive = true, usesAdb = false, hasHost = true))

        tick.abandon()

        assertTrue(tick.tryBegin(alive = true, usesAdb = false, hasHost = true))
    }

    @Test
    fun a_worker_that_throws_frees_the_slot_and_is_told_once_per_down_period() {
        val tick = ShizukuProbeTick(ShizukuHostProbe())
        val failing = FakeProbeEnv().apply { roundTripThrows = IllegalStateException("store locked") }

        repeat(3) {
            assertTrue(tick.tryBegin(alive = true, usesAdb = false, hasHost = true))
            tick.run(failing, fakeHost())
        }

        assertEquals(1, count(workerWords))
    }

    @Test
    fun a_worker_failure_is_told_again_after_the_host_answered_in_between() {
        val tick = ShizukuProbeTick(ShizukuHostProbe())
        val failing = FakeProbeEnv().apply { roundTripThrows = IllegalStateException("x") }
        // A different class, so the journal's own repeat gate (identical lines within its window) does not thin the second line.
        val failingAgain = FakeProbeEnv().apply { roundTripThrows = IllegalArgumentException("x") }
        val answering = FakeProbeEnv().apply { trip = ProbeTrip.Answered(false) }

        tick.tryBegin(true, false, true); tick.run(failing, fakeHost())
        tick.tryBegin(true, false, true); tick.run(answering, fakeHost())
        tick.tryBegin(true, false, true); tick.run(failingAgain, fakeHost())

        assertEquals(2, count(workerWords))
    }
}
