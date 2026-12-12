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
        ShizukuRecorderHealth.reset()
    }

    @After
    fun tearDown() {
        ShizukuRecorderHealth.forgetRetiresForTest()
        ShizukuRecorderHealth.reset()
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

    // ---- G05-D r1: the stamp is dated when it is made ----

    @Test
    fun a_death_after_a_long_lock_wait_is_still_the_retires_own() {
        val host = fakeHost()
        val startedAt = env.now
        env.beforeStampMs = 40_000L // the lock wait and the at-lock round trip
        env.afterStampMs = 8_000L // a hung destroy, the stop and the wait for the death

        probe.probeOnce(env, host)

        val diedAt = env.now // 48 s after the probe started, 8 s after the stamp
        assertTrue(diedAt - startedAt > ShizukuHostProbe.OWN_RETIRE_WINDOW_MS)
        assertTrue(probe.isOwnRetireDeath(host.asBinder(), diedAt))
    }

    @Test
    fun the_back_off_runs_from_the_stamp_not_from_the_probe_start() {
        env.beforeStampMs = 30_000L
        probe.probeOnce(env, fakeHost())
        // 2 min after the START but only 1.5 min after the stamp: still backing off.
        env.now = 1_000_000L + ShizukuHostProbe.FIRST_BACKOFF_MS + 10_000L

        assertEquals(ProbeOutcome.BACKING_OFF, probe.probeOnce(env, fakeHost()))
    }

    @Test
    fun a_window_covers_the_destroy_and_the_wait_for_the_death() {
        assertTrue(
            ShizukuHostProbe.OWN_RETIRE_WINDOW_MS >=
                RecorderBackend.DESTROY_CAP_MS + RecorderBackend.TEARDOWN_TIMEOUT_MS,
        )
    }

    // ---- G05-D r1: a retire count that cannot be read is no retire ----

    @Test
    fun a_retire_count_that_throws_is_no_retire_and_the_round_trip_still_ran() {
        env.ledger.throwOnCount = true

        assertEquals(ProbeOutcome.NO_BOOT_COUNT, probe.probeOnce(env, fakeHost()))

        assertTrue(env.retired.isEmpty())
    }

    @Test
    fun a_retire_count_that_throws_still_lets_an_answer_through() {
        env.ledger.throwOnCount = true
        env.trip = ProbeTrip.Answered(recording = false)

        assertEquals(ProbeOutcome.ANSWERED, probe.probeOnce(env, fakeHost()))
    }

    // ---- G05-D r1: the death hook decision, with a fake clock ----

    @Test
    fun the_retires_death_causes_one_rebind_and_no_forced_relaunch() {
        val host = fakeHost()
        var rebinds = 0
        env.onRewarm = { RetireRebind.run { rebinds++; RebindStart.STARTED } }
        ShizukuRecorderHealth.onConnected(env.now)

        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, host))
        val action = probe.onRecorderDeath(usesAdb = false, binder = host.asBinder(), nowMs = env.now + 2_000)

        assertEquals(DeathAction.OWN_RETIRE_REBINDS, action)
        assertEquals(1, rebinds)
        assertEquals(0, ShizukuRecorderHealth.counts().deathsAfterBind)
    }

    @Test
    fun a_death_of_another_binder_is_counted_and_relaunched() {
        val host = fakeHost()
        probe.probeOnce(env, host)
        ShizukuRecorderHealth.onConnected(env.now)

        val action = probe.onRecorderDeath(usesAdb = false, binder = fakeHost().asBinder(), nowMs = env.now + 2_000)

        assertEquals(DeathAction.RELAUNCH, action)
        assertEquals(1, ShizukuRecorderHealth.counts().deathsAfterBind)
    }

    @Test
    fun a_death_after_the_window_is_counted_and_relaunched() {
        val host = fakeHost()
        probe.probeOnce(env, host)
        ShizukuRecorderHealth.onConnected(env.now)

        val action = probe.onRecorderDeath(usesAdb = false, binder = host.asBinder(), nowMs = env.now + ShizukuHostProbe.OWN_RETIRE_WINDOW_MS + 1)

        assertEquals(DeathAction.RELAUNCH, action)
        assertEquals(1, ShizukuRecorderHealth.counts().deathsAfterBind)
    }

    @Test
    fun a_death_with_no_retire_made_is_counted_and_relaunched() {
        ShizukuRecorderHealth.onConnected(env.now)

        val action = probe.onRecorderDeath(usesAdb = false, binder = fakeHost().asBinder(), nowMs = env.now + 1_000)

        assertEquals(DeathAction.RELAUNCH, action)
        assertEquals(1, ShizukuRecorderHealth.counts().deathsAfterBind)
    }

    @Test
    fun in_adb_mode_a_death_is_relaunched_and_leaves_the_shizuku_counts_alone() {
        val host = fakeHost()
        probe.probeOnce(env, host)
        ShizukuRecorderHealth.onConnected(env.now)

        val action = probe.onRecorderDeath(usesAdb = true, binder = host.asBinder(), nowMs = env.now + 1_000)

        assertEquals(DeathAction.RELAUNCH, action)
        assertEquals(0, ShizukuRecorderHealth.counts().deathsAfterBind)
    }
}
