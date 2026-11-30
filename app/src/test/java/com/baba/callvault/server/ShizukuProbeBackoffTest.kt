/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.ReadinessNotice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** W3-G05 §16.1: retires backed off, capped and told. Fake clock; nothing waits. */
class ShizukuProbeBackoffTest {

    private val probe = ShizukuHostProbe()
    private val env = FakeProbeEnv()
    private val minute = 60_000L

    @Before
    fun setUp() {
        ShizukuRecorderHealth.forgetRetiresForTest()
    }

    @After
    fun tearDown() {
        ShizukuRecorderHealth.forgetRetiresForTest()
    }

    /** A host that throws on every probe: each retire is followed by a new host that fails too. */
    @Test
    fun a_host_that_never_answers_is_retired_three_times_then_left_and_told() {
        // t = 0: the first retire has no wait.
        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, fakeHost()))

        // The new host fails at once: 2 minutes must pass first.
        env.now += 1 * minute
        assertEquals(ProbeOutcome.BACKING_OFF, probe.probeOnce(env, fakeHost()))
        env.now += 1 * minute
        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, fakeHost()))

        // The second retire waits 4 minutes.
        env.now += 3 * minute
        assertEquals(ProbeOutcome.BACKING_OFF, probe.probeOnce(env, fakeHost()))
        env.now += 1 * minute
        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, fakeHost()))

        // Three retires: the cap. However long it waits, the probe only logs now.
        env.now += 6 * 60 * minute
        assertEquals(ProbeOutcome.STOOD_DOWN, probe.probeOnce(env, fakeHost()))
        assertEquals(3, env.retired.size)
        assertEquals(3, env.rewarms)
        assertTrue(ShizukuRecorderHealth.probeStoodDown())
    }

    @Test
    fun a_stood_down_probe_makes_a_ready_recorder_say_shizuku_killed() {
        repeat(3) { env.now += 6 * 60 * minute; probe.probeOnce(env, fakeHost()) }
        assertTrue(ShizukuRecorderHealth.probeStoodDown())

        val notice = ReadinessNotice.ofShizuku(
            ready = true, micOff = false, phonePermissionOff = false, autoBlocked = false, status = ShizukuStatus.READY,
            counts = ShizukuRecorderHealth.counts(), shizukuDied = false, recoveryStuck = false,
            probeStoodDown = ShizukuRecorderHealth.probeStoodDown(),
        )

        assertEquals(ReadinessNotice.SHIZUKU_KILLED, notice)
    }

    @Test
    fun a_ready_recorder_that_was_never_stood_down_stays_ready() {
        val notice = ReadinessNotice.ofShizuku(
            ready = true, micOff = false, phonePermissionOff = false, autoBlocked = false, status = ShizukuStatus.READY,
            counts = ShizukuRecorderHealth.counts(), shizukuDied = false, recoveryStuck = false,
            probeStoodDown = false,
        )

        assertEquals(ReadinessNotice.READY, notice)
    }

    @Test
    fun the_stand_down_line_names_the_cap_the_probe_uses() {
        assertTrue(com.baba.callvault.utils.safelog.templates.SetupLines.PROBE_STOOD_DOWN.text.contains("after ${ShizukuHostProbe.RETIRE_CAP_PER_BOOT} retires"))
    }

    @Test
    fun a_connect_does_not_clear_the_stand_down() {
        env.ledger.stored = 7 to 3
        env.trip = ProbeTrip.Answered(recording = false)
        probe.probeOnce(env, fakeHost())

        ShizukuRecorderHealth.onConnected(env.now)

        assertTrue(ShizukuRecorderHealth.probeStoodDown())
    }

    @Test
    fun a_host_that_answers_once_after_a_retire_resets_the_run() {
        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, fakeHost()))
        // The new host answers.
        val fresh = fakeHost()
        env.trip = ProbeTrip.Answered(recording = false)
        assertEquals(ProbeOutcome.ANSWERED, probe.probeOnce(env, fresh))
        // And later fails: no wait, it was healthy in between.
        env.trip = ProbeTrip.Failed(android.os.DeadObjectException())
        env.now += 10_000
        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, fresh))
        assertEquals(2, env.retired.size)
    }

    @Test
    fun a_process_restart_in_the_same_boot_keeps_the_saved_count() {
        repeat(2) { env.now += 6 * 60 * minute; probe.probeOnce(env, fakeHost()) }
        assertEquals(2, env.ledger.stored?.second)

        // A new process: a new probe object, the same ledger and the same boot.
        val restarted = ShizukuHostProbe()
        env.now += 6 * 60 * minute
        assertEquals(ProbeOutcome.RETIRED, restarted.probeOnce(env, fakeHost()))
        env.now += 6 * 60 * minute
        assertEquals(ProbeOutcome.STOOD_DOWN, restarted.probeOnce(env, fakeHost()))
        assertEquals(3, env.ledger.stored?.second)
    }

    @Test
    fun a_new_boot_starts_a_new_count() {
        env.ledger.stored = 6 to 3

        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, fakeHost()))

        assertEquals(7 to 1, env.ledger.stored)
        assertFalse(ShizukuRecorderHealth.probeStoodDown())
    }
}
