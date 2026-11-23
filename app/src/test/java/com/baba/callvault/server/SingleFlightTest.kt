package com.baba.callvault.server

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #95: however many paths ask for the recorder at once, the bring-up runs once. */
class SingleFlightTest {

    @Test
    fun concurrent_callers_run_the_work_once_and_share_its_result() {
        val flight = SingleFlight<Boolean>()
        val runs = AtomicInteger()
        val joined = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            // The first caller holds the run open until every other caller has arrived.
            val first = pool.submit<Boolean> {
                flight.run { runs.incrementAndGet(); started.countDown(); release.await(5, TimeUnit.SECONDS); true }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val others = (1..6).map { pool.submit<Boolean> { flight.run(onJoin = { joined.incrementAndGet() }) { runs.incrementAndGet(); false } } }
            // Wait until all six are parked as joiners, then let the first finish.
            val deadline = System.currentTimeMillis() + 5_000
            while (joined.get() < 6 && System.currentTimeMillis() < deadline) Thread.sleep(5)
            assertEquals(6, joined.get())
            release.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS))
            others.forEach { assertTrue("a joiner takes the first run's result", it.get(5, TimeUnit.SECONDS)) }
            assertEquals("the work ran exactly once", 1, runs.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun a_caller_after_the_run_has_finished_starts_a_new_one() {
        val flight = SingleFlight<Int>()
        val runs = AtomicInteger()
        assertEquals(1, flight.run { runs.incrementAndGet() })
        assertEquals(2, flight.run { runs.incrementAndGet() })
    }

    @Test
    fun a_failure_reaches_the_joiners_and_the_next_caller_can_try_again() {
        val flight = SingleFlight<Int>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<Result<Int>> {
                runCatching { flight.run { started.countDown(); release.await(5, TimeUnit.SECONDS); error("launch failed") } }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val joinedFlag = AtomicInteger()
            val second = pool.submit<Result<Int>> { runCatching { flight.run(onJoin = { joinedFlag.incrementAndGet() }) { 7 } } }
            val deadline = System.currentTimeMillis() + 5_000
            while (joinedFlag.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(5)
            release.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS).isFailure)
            assertTrue(second.get(5, TimeUnit.SECONDS).isFailure)
            assertEquals(7, flight.run { 7 })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a joiner with a deadline gives up on a wedged leader and the leader is not disturbed`() {
        val flight = SingleFlight<Int>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val leader = pool.submit<Int> { flight.run { started.countDown(); release.await(10, TimeUnit.SECONDS); 5 } }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val begun = System.nanoTime()
            val joiner = pool.submit<Result<Int>> { runCatching { flight.run(joinTimeoutMs = 300) { 9 } } }
            val outcome = joiner.get(5, TimeUnit.SECONDS)
            val tookMs = (System.nanoTime() - begun) / 1_000_000
            assertTrue("gave up at the deadline, took $tookMs ms", tookMs < 3_000)
            assertTrue(outcome.exceptionOrNull() is java.util.concurrent.TimeoutException)
            release.countDown()
            assertEquals(5, leader.get(5, TimeUnit.SECONDS))
            assertEquals("the next caller starts a new run", 7, flight.run { 7 })
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    // --- background pairing probe: it must never delay or restrict a call's bring-up ---

    @Test
    fun a_restricted_run_skips_when_a_bring_up_is_already_in_flight() {
        val flight = SingleFlight<Boolean>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val leader = pool.submit<Boolean> { flight.run { started.countDown(); release.await(5, TimeUnit.SECONDS); true } }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            var ran = false
            val result = flight.runRestrictedIfIdle { ran = true; false }
            assertEquals(null, result)
            assertTrue("the probe's work did not run", !ran)
            release.countDown()
            assertTrue(leader.get(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun a_restricted_run_on_an_idle_flight_runs_and_returns() {
        val flight = SingleFlight<Boolean>()
        assertEquals(true, flight.runRestrictedIfIdle { true })
        assertEquals("the flight is free again", 5, SingleFlight<Int>().run { 5 })
    }

    @Test
    fun a_call_arriving_during_a_restricted_run_gets_its_own_unrestricted_run_after_it_ends() {
        val flight = SingleFlight<String>(restrictedWaitMs = 5_000)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val probe = pool.submit<String?> { flight.runRestrictedIfIdle { started.countDown(); release.await(5, TimeUnit.SECONDS); "restricted" } }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val call = pool.submit<String> { flight.run { "unrestricted" } }
            Thread.sleep(100)
            release.countDown()
            assertEquals("restricted", probe.get(5, TimeUnit.SECONDS))
            assertEquals("the call did not inherit the probe's result", "unrestricted", call.get(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun a_call_does_not_wait_longer_than_the_bound_for_a_restricted_run() {
        val flight = SingleFlight<String>(restrictedWaitMs = 200)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val probe = pool.submit<String?> { flight.runRestrictedIfIdle { started.countDown(); release.await(10, TimeUnit.SECONDS); "restricted" } }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val t0 = System.currentTimeMillis()
            val call = flight.run { "unrestricted" }
            assertEquals("unrestricted", call)
            assertTrue("waited about the bound, not for the probe", System.currentTimeMillis() - t0 < 3_000)
            release.countDown()
            probe.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }
}
