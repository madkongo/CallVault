/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import androidx.work.ListenableWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #597 commit 3a: the guard core (design r2 §3.1-§3.8, delta C17): the grace timer (T11, T42 guard half), the damper
 * (T10), the re-hold lock timeout (T29), the ConditionLost mapping, the 10 s fallback and the lines. The world (the receiver,
 * the network callback, the reads, the journal, the clock) is a fake; the re-hold's enqueue is a fake step (delta §6 step 2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConditionGuardTest {

    private val wifi = NetCaps(internet = true, validated = true, notMetered = true, notRoaming = true)
    private val mobile = wifi.copy(notMetered = false)
    private val plugged = BatteryReading(plugged = 1, status = 2, level = 80, scale = 100)
    private val unplugged = plugged.copy(plugged = 0, status = 3)

    private class FakeSources(
        var next: SourceRead,
        private val failRegister: Map<ConditionSource, Throwable> = emptyMap(),
        private val failClose: Map<ConditionSource, Throwable> = emptyMap(),
    ) : ConditionSources {
        var sink: (ConditionEvent) -> Unit = {}
        var reads = 0
        var closes = 0

        override fun register(needs: RunNeeds, sink: (ConditionEvent) -> Unit): ConditionRegistration {
            this.sink = sink
            return object : ConditionRegistration {
                override val failed = failRegister
                override fun close(): Map<ConditionSource, Throwable> = failClose.also { closes++ }
            }
        }

        override fun read(needs: RunNeeds): SourceRead = next.also { reads++ }
    }

    private val lines = mutableListOf<String>()

    private fun TestScope.guard(
        sources: FakeSources,
        vararg needs: ConditionNeed,
        firedAtWall: Long? = null,
        carried: Int = 0,
        timers: CoroutineScope = backgroundScope,
    ) = ConditionGuard(
        worker = ConditionWorker.SYNC,
        needs = RunNeeds(needs.toSet()),
        sources = sources,
        journal = { lines += it.render() },
        timers = timers,
        elapsed = { testScheduler.currentTime },
        wall = { WALL_NOW + testScheduler.currentTime },
        firedAtWall = firedAtWall,
        carriedShortLosses = carried,
    )

    private fun linesWith(text: String) = lines.filter { text in it }

    // ---- T42 guard half and T11: the grace timer

    @Test
    fun `a blocked default network is no stop within 3 s, and a loss when still blocked at 3 s`() = runTest {
        val sources = FakeSources(SourceRead(net = NetRead.Seen(1, wifi)))
        val guard = guard(sources, ConditionNeed.UNMETERED)
        assertNull(guard.start())
        sources.sink(ConditionEvent.NetBlocked(1, true))
        advanceTimeBy(2_999)
        runCurrent()
        assertNull(guard.lost)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(ConditionNeed.UNMETERED, guard.lost)
        assertEquals(listOf("SYNC: run condition UNMETERED lost after 3s; the run stops"), linesWith("lost after"))
        guard.close()
    }

    @Test
    fun `blocked then unblocked inside the grace, or blocked on another network, is no stop`() = runTest {
        val sources = FakeSources(SourceRead(net = NetRead.Seen(1, wifi)))
        val guard = guard(sources, ConditionNeed.CONNECTED)
        assertNull(guard.start())
        sources.sink(ConditionEvent.NetBlocked(1, true))
        advanceTimeBy(2_000)
        sources.sink(ConditionEvent.NetBlocked(1, false))
        sources.sink(ConditionEvent.NetBlocked(9, true))
        advanceTimeBy(10_000)
        runCurrent()
        assertNull(guard.lost)
        // The timer still works afterwards: the default lost for 3 s is a stop, and not before.
        sources.sink(ConditionEvent.NetLost(1))
        advanceTimeBy(2_999)
        runCurrent()
        assertNull(guard.lost)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(ConditionNeed.CONNECTED, guard.lost)
        guard.close()
    }

    @Test
    fun `the network lost and back within 3 s is no stop, and a metered default is a stop at once`() = runTest {
        val sources = FakeSources(SourceRead(net = NetRead.Seen(1, wifi)))
        val guard = guard(sources, ConditionNeed.UNMETERED)
        assertNull(guard.start())
        sources.sink(ConditionEvent.NetLost(1))
        advanceTimeBy(2_500)
        sources.sink(ConditionEvent.NetCapsChanged(2, wifi))
        advanceTimeBy(10_000)
        runCurrent()
        assertNull(guard.lost)
        sources.sink(ConditionEvent.NetCapsChanged(3, mobile))
        assertEquals("immediate, no timer involved", ConditionNeed.UNMETERED, guard.lost)
        guard.close()
    }

    // ---- the ConditionLost mapping (r2 §3.6)

    @Test
    fun `a loss cancels the body, and run returns null with the loss line`() = runTest {
        val sources = FakeSources(SourceRead(battery = plugged))
        val guard = guard(sources, ConditionNeed.CHARGING)
        assertNull(guard.start())
        launch {
            delay(5_000)
            sources.sink(ConditionEvent.Broadcast(ConditionNeed.CHARGING, false))
        }
        val result = withTimeout(60_000) { guard.run { awaitCancellation() } }
        runCurrent()
        assertNull(result)
        assertEquals(ConditionNeed.CHARGING, guard.lost)
        assertEquals(listOf("SYNC: run condition CHARGING lost after 5s; the run stops"), linesWith("lost after"))
        guard.close()
    }

    @Test
    fun `the worker's own cancellation leaves run as a cancellation, even when a loss came with it`() = runTest {
        val sources = FakeSources(SourceRead(battery = plugged))
        val guard = guard(sources, ConditionNeed.CHARGING)
        assertNull(guard.start())
        var returned = false
        val worker = launch {
            guard.run { awaitCancellation() }
            returned = true
        }
        runCurrent()
        sources.sink(ConditionEvent.Broadcast(ConditionNeed.CHARGING, false))
        worker.cancel()
        runCurrent()
        assertTrue(worker.isCancelled)
        assertFalse("a WorkManager stop must never become a normal return", returned)
        guard.close()
    }

    // ---- T29: the re-hold lock timeout

    @Test
    fun `a re-hold lock held past 10 s is a timed-out retry, and the guard holds no lock after it`() = runTest {
        val sources = FakeSources(SourceRead(battery = unplugged))
        val guard = guard(sources, ConditionNeed.CHARGING)
        assertEquals(ConditionNeed.CHARGING, guard.start())
        val order = Mutex()
        order.lock(owner = "a Stop that never ends")
        var stepRan = false
        val result = guard.rehold(order) { _, _ -> stepRan = true; ListenableWorker.Result.success() }
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(10_000L, testScheduler.currentTime)
        assertFalse(stepRan)
        assertEquals(1, linesWith("could not finish within 10s").size)
        order.unlock(owner = "a Stop that never ends")
        // A step that hangs under the lock: the same bound, and the lock is released.
        val hung = guard.rehold(order) { _, _ -> awaitCancellation() }
        assertEquals(ListenableWorker.Result.retry(), hung)
        assertEquals(20_000L, testScheduler.currentTime)
        assertFalse(order.isLocked)
        guard.close()
    }

    @Test
    fun `after its enqueue a re-hold stands, whatever fails later, and before it a failure is a told retry`() = runTest {
        val sources = FakeSources(SourceRead(battery = unplugged))
        val guard = guard(sources, ConditionNeed.CHARGING)
        assertEquals(ConditionNeed.CHARGING, guard.start())
        val order = Mutex()
        val timedOutAfter = guard.rehold(order) { _, progress -> progress.markEnqueued(); awaitCancellation() }
        assertEquals(ListenableWorker.Result.success(), timedOutAfter)
        val threwAfter = guard.rehold(order) { _, progress -> progress.markEnqueued(); error("born-dead read failed") }
        assertEquals(ListenableWorker.Result.success(), threwAfter)
        assertEquals(2, linesWith("was queued, then a later step did not finish").size)
        val threwBefore = guard.rehold(order) { _, _ -> error("enqueue refused") }
        assertEquals(ListenableWorker.Result.retry(), threwBefore)
        assertEquals(1, linesWith("SYNC: the hold after run condition CHARGING failed (").size)
        guard.close()
    }

    // ---- T10: the damper

    @Test
    fun `the damper waits 0, 0, then 1, 2, 4 up to 30 min, and a 5 min run starts the count again`() {
        val minutes = (1..10).map { ConditionDamper.delayMs(it) / 60_000L }
        assertEquals(listOf(0L, 0L, 1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L), minutes)
        assertEquals(0L, ConditionDamper.delayMs(0))
        assertEquals(30L, ConditionDamper.delayMs(Int.MAX_VALUE) / 60_000L)
        assertEquals(4, ConditionDamper.next(3, ranMs = 299_999L))
        assertEquals(0, ConditionDamper.next(3, ranMs = 300_000L))
    }

    @Test
    fun `an unmet start is a short loss, with its line, and arms nothing`() = runTest {
        val sources = FakeSources(SourceRead(battery = unplugged))
        val guard = guard(sources, ConditionNeed.CHARGING, carried = 2)
        assertEquals(ConditionNeed.CHARGING, guard.start())
        var asked: ReholdRequest? = null
        guard.rehold(Mutex()) { request, _ -> asked = request; ListenableWorker.Result.success() }
        assertEquals(ReholdRequest(ConditionNeed.CHARGING, atStart = true, shortLosses = 3, delayMs = 60_000L), asked)
        assertEquals(listOf("SYNC: run condition CHARGING not met at the start; nothing was started"), linesWith("not met at the start"))
        sources.sink(ConditionEvent.Broadcast(ConditionNeed.CHARGING, false))
        runCurrent()
        assertNull("nothing was armed, so no mid-run loss", guard.lost)
        guard.close()
    }

    @Test
    fun `a mid-run loss after 5 min carries no short loss, and one before it carries one more`() = runTest {
        val sources = FakeSources(SourceRead(battery = plugged))
        val long = guard(sources, ConditionNeed.CHARGING, carried = 4)
        assertNull(long.start())
        advanceTimeBy(6 * 60_000L)
        sources.sink(ConditionEvent.Broadcast(ConditionNeed.CHARGING, false))
        var asked: ReholdRequest? = null
        long.rehold(Mutex()) { request, _ -> asked = request; ListenableWorker.Result.success() }
        assertEquals(ReholdRequest(ConditionNeed.CHARGING, atStart = false, shortLosses = 0, delayMs = 0L), asked)
        long.close()
        val short = guard(sources, ConditionNeed.CHARGING, carried = 4)
        assertNull(short.start())
        advanceTimeBy(60_000L)
        sources.sink(ConditionEvent.Broadcast(ConditionNeed.CHARGING, false))
        short.rehold(Mutex()) { request, _ -> asked = request; ListenableWorker.Result.success() }
        assertEquals(ReholdRequest(ConditionNeed.CHARGING, atStart = false, shortLosses = 5, delayMs = 4 * 60_000L), asked)
        short.close()
    }

    // ---- the 10 s fallback and the unread line (r2 §3.2, §3.3)

    @Test
    fun `an unreadable battery is told once and read every 10 s until it can be read, and a read then decides`() = runTest {
        val sources = FakeSources(SourceRead(battery = null, platformCapacity = Int.MIN_VALUE))
        val guard = guard(sources, ConditionNeed.CHARGING, firedAtWall = WALL_NOW - 5_000L)
        assertNull("fired 5 s ago: met", guard.start())
        assertEquals(listOf("SYNC: run condition CHARGING could not be read at the start (taken as met: true); its events still decide"), linesWith("could not be read"))
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(2, sources.reads)
        assertNull("still unreadable: the value stands", guard.lost)
        sources.next = SourceRead(battery = unplugged)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(3, sources.reads)
        assertEquals(ConditionNeed.CHARGING, guard.lost)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("readable: the re-reads stop", 3, sources.reads)
        assertEquals(1, linesWith("could not be read").size)
        guard.close()
    }

    @Test
    fun `a network callback that cannot be registered is told, and the network is read every 10 s instead`() = runTest {
        val sources = FakeSources(
            SourceRead(net = NetRead.Seen(1, wifi)),
            failRegister = mapOf(ConditionSource.NETWORK to RuntimeException("too many requests")),
        )
        val guard = guard(sources, ConditionNeed.UNMETERED)
        assertNull(guard.start())
        assertEquals(1, linesWith("SYNC: the NETWORK events could not be watched (").size)
        sources.next = SourceRead(net = NetRead.Seen(2, mobile))
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(ConditionNeed.UNMETERED, guard.lost)
        guard.close()
    }

    @Test
    fun `close tells an unregister that failed, stops the grace timer and ignores later events`() = runTest {
        val sources = FakeSources(
            SourceRead(net = NetRead.Seen(1, wifi)),
            failClose = mapOf(
                ConditionSource.NETWORK to IllegalArgumentException("not registered"),
                ConditionSource.BROADCASTS to SecurityException("binder"),
            ),
        )
        val guard = guard(sources, ConditionNeed.CONNECTED)
        assertNull(guard.start())
        sources.sink(ConditionEvent.NetLost(1))
        guard.close()
        advanceTimeBy(10_000)
        runCurrent()
        sources.sink(ConditionEvent.NetCapsChanged(2, wifi.copy(internet = false)))
        advanceTimeBy(10_000)
        runCurrent()
        assertNull(guard.lost)
        assertEquals(1, sources.closes)
        // Not registered (IllegalArgumentException) leaves nothing behind; any other failure may leave the watch (review L1).
        assertEquals(1, linesWith("SYNC: the NETWORK watch was already removed when the run ended (").size)
        assertEquals(0, linesWith("SYNC: the NETWORK watch could not be removed").size)
        assertEquals(1, linesWith("SYNC: the BROADCASTS watch could not be removed (").size)
    }

    // ---- the guard's own job ends with close() (r1 review M1)

    @Test
    fun `a guard on the run's own scope lets the run end after close, and a loss line queued just before close is still written`() = runTest {
        val sources = FakeSources(SourceRead(battery = plugged))
        withTimeout(60_000) {
            coroutineScope {
                val guard = this@runTest.guard(sources, ConditionNeed.CHARGING, timers = this)
                assertNull(guard.start())
                sources.sink(ConditionEvent.Broadcast(ConditionNeed.CHARGING, false))
                guard.close()
            }
        }
        assertEquals(listOf("SYNC: run condition CHARGING lost after 0s; the run stops"), linesWith("lost after"))
    }

    // ---- a CancellationException that is not the worker's own stop (r1 review M2)

    private fun TestScope.unmetGuard(): ConditionGuard {
        val guard = guard(FakeSources(SourceRead(battery = unplugged)), ConditionNeed.CHARGING)
        assertEquals(ConditionNeed.CHARGING, guard.start())
        return guard
    }

    @Test
    fun `a nested timeout after the enqueue leaves the hold standing and is told`() = runTest {
        val guard = unmetGuard()
        val result = guard.rehold(Mutex()) { _, progress -> progress.markEnqueued(); withTimeout(1) { awaitCancellation() } }
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(1, linesWith("SYNC: the hold after run condition CHARGING was queued, then a later step did not finish (TimeoutCancellationException").size)
        assertEquals(0, linesWith("retries on its back-off").size)
    }

    @Test
    fun `a cancelled future before the enqueue is a told retry, not a failed run`() = runTest {
        val guard = unmetGuard()
        val result = guard.rehold(Mutex()) { _, _ -> throw java.util.concurrent.CancellationException("future cancelled") }
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(1, linesWith("SYNC: the hold after run condition CHARGING failed (CancellationException").size)
    }

    @Test
    fun `the worker's own stop during a re-hold still stops it, even after the enqueue`() = runTest {
        val guard = unmetGuard()
        var result: ListenableWorker.Result? = null
        val caller = launch { result = guard.rehold(Mutex()) { _, progress -> progress.markEnqueued(); awaitCancellation() } }
        runCurrent()
        caller.cancel()
        runCurrent()
        assertTrue(caller.isCancelled)
        assertNull("a WorkManager stop is never turned into a result", result)
        assertEquals(0, linesWith("did not finish").size)
    }

    @Test
    fun `a re-hold asked for by a worker already stopped does nothing and writes nothing`() = runTest {
        val guard = unmetGuard()
        var stepRan = false
        val caller = launch {
            coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            guard.rehold(Mutex()) { _, _ -> stepRan = true; ListenableWorker.Result.success() }
        }
        runCurrent()
        assertTrue(caller.isCancelled)
        assertFalse(stepRan)
        assertEquals(0, linesWith("not met at the start").size)
    }

    private companion object {
        const val WALL_NOW = 1_800_000_000_000L
    }
}
