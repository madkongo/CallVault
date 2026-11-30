/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The decision table of W3-G05 §14.6 (as changed by §15.3 and §16.1), one test per row. */
class ShizukuHostProbeTest {

    private val probe = ShizukuHostProbe()
    private val env = FakeProbeEnv()

    @Before
    fun setUp() {
        ShizukuRecorderHealth.forgetRetiresForTest()
    }

    @After
    fun tearDown() {
        ShizukuRecorderHealth.forgetRetiresForTest()
    }

    @Test
    fun an_answer_changes_nothing() {
        val host = fakeHost()
        env.trip = ProbeTrip.Answered(recording = false)

        assertEquals(ProbeOutcome.ANSWERED, probe.probeOnce(env, host))

        assertTrue(env.retired.isEmpty())
        assertEquals(0, env.rewarms)
        assertEquals(0, env.ledger.stored?.second ?: 0)
    }

    @Test
    fun a_timeout_is_unknown_and_keeps_the_binder() {
        env.trip = ProbeTrip.Unknown

        assertEquals(ProbeOutcome.UNKNOWN, probe.probeOnce(env, fakeHost()))

        assertTrue(env.retired.isEmpty())
    }

    @Test
    fun a_definitive_failure_with_no_call_and_no_recording_seen_retires_and_rebinds() {
        val host = fakeHost()

        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, host))

        assertEquals(listOf(host), env.retired)
        assertEquals(1, env.rewarms)
        assertEquals(1, env.ledger.stored?.second)
    }

    @Test
    fun a_failure_during_a_call_is_logged_only() {
        env.callActive = true

        assertEquals(ProbeOutcome.DURING_CALL, probe.probeOnce(env, fakeHost()))

        assertTrue(env.retired.isEmpty())
        assertEquals(0, env.rewarms)
    }

    @Test
    fun a_host_last_seen_recording_is_never_cleared() {
        val host = fakeHost()
        env.trip = ProbeTrip.Answered(recording = true)
        probe.probeOnce(env, host)
        env.trip = ProbeTrip.Failed(android.os.DeadObjectException())

        assertEquals(ProbeOutcome.LAST_RECORDING, probe.probeOnce(env, host))

        assertTrue(env.retired.isEmpty())
    }

    @Test
    fun an_answer_of_another_binder_counts_as_never_answered() {
        val old = fakeHost()
        env.trip = ProbeTrip.Answered(recording = true)
        probe.probeOnce(env, old)
        val fresh = fakeHost()
        env.trip = ProbeTrip.Failed(android.os.DeadObjectException())

        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, fresh))

        assertEquals(listOf(fresh), env.retired)
    }

    @Test
    fun a_last_answer_of_not_recording_allows_the_retire() {
        val host = fakeHost()
        env.trip = ProbeTrip.Answered(recording = false)
        probe.probeOnce(env, host)
        env.trip = ProbeTrip.Failed(android.os.DeadObjectException())

        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, host))
    }

    @Test
    fun a_binder_that_no_longer_pings_is_the_death_paths_not_the_probes() {
        env.pings = false

        assertEquals(ProbeOutcome.HOST_GONE, probe.probeOnce(env, fakeHost()))

        assertTrue(env.retired.isEmpty())
    }

    @Test
    fun an_unreadable_boot_count_means_no_retire() {
        env.boot = -1

        assertEquals(ProbeOutcome.NO_BOOT_COUNT, probe.probeOnce(env, fakeHost()))

        assertTrue(env.retired.isEmpty())
    }

    @Test
    fun the_retire_count_is_saved_before_the_destroy() {
        probe.probeOnce(env, fakeHost())

        assertEquals(listOf("record"), env.ledger.events)
        // The fake's retire() calls beforeDestroy() first and only then records "destroy".
        assertEquals(listOf("destroy", "rewarm"), env.order)
        assertEquals(1, env.ledger.stored?.second)
    }

    @Test
    fun a_count_that_could_not_be_saved_leaves_the_recorder_alone() {
        env.ledger.failWrites = true

        assertEquals(ProbeOutcome.NOT_RETIRED, probe.probeOnce(env, fakeHost()))

        assertTrue(env.retired.isEmpty())
        assertEquals(0, env.rewarms)
    }

    @Test
    fun a_retire_refused_at_the_lock_does_not_use_up_a_retire() {
        env.retireResult = ProbeRetire.CALL_UP

        assertEquals(ProbeOutcome.NOT_RETIRED, probe.probeOnce(env, fakeHost()))

        assertEquals(0, env.ledger.stored?.second ?: 0)
        assertEquals(0, env.rewarms)
    }

    @Test
    fun a_death_of_the_probes_own_retire_is_recognised_by_binder_and_time() {
        val host = fakeHost()
        probe.probeOnce(env, host)

        assertTrue(probe.isOwnRetireDeath(host.asBinder(), env.now + 1_000))
        assertFalse(probe.isOwnRetireDeath(fakeHost().asBinder(), env.now + 1_000))
        assertFalse(probe.isOwnRetireDeath(host.asBinder(), env.now + ShizukuHostProbe.OWN_RETIRE_WINDOW_MS + 1))
        assertFalse(probe.isOwnRetireDeath(null, env.now))
    }

    @Test
    fun a_stamp_is_made_only_when_a_retire_was_going_to_happen() {
        env.callActive = true
        val host = fakeHost()
        probe.probeOnce(env, host)

        assertFalse(probe.isOwnRetireDeath(host.asBinder(), env.now))
    }

    @Test
    fun the_saved_count_is_shown_to_the_readiness_notice() {
        env.ledger.stored = 7 to 2
        env.trip = ProbeTrip.Answered(recording = false)
        probe.probeOnce(env, fakeHost())
        assertFalse(ShizukuRecorderHealth.probeStoodDown())

        env.ledger.stored = 7 to 3
        probe.probeOnce(env, fakeHost())

        assertTrue(ShizukuRecorderHealth.probeStoodDown())
        
    }
}
