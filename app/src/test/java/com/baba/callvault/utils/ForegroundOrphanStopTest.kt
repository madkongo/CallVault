/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.annotation.SuppressLint
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.testing.TestListenableWorkerBuilder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 round 5: an ORPHANED WorkManager foreground service (its instance up, no run of ours holding it) is brought down by a STOP
 * the promoter sends itself, and the promotion goes ahead once the instance is confirmed down; a refused send with the instance still up
 * promotes at once; a STOP not handled in time defers and the next attempt sends again. The STOP is never sent while a run of ours is in
 * the registry, while a cancel of ours is on its way, or right after a run of ours returned. Also: a stopped run that has not returned does
 * not block once the service is confirmed down (A2), a burst of cancels cannot hold the cancel window open past its bound (A2), and a run
 * that never went foreground stamps no end (A7).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundOrphanStopTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    class Probe(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        internal val promotion = ForegroundPromotion(this)
        override suspend fun doWork(): Result = promotion.settling { body(this) }
        companion object {
            @Volatile var body: suspend (Probe) -> ListenableWorker.Result = { ListenableWorker.Result.success() }
        }
    }

    private val updates = AtomicInteger()
    private val reads = AtomicInteger()
    private val sends = AtomicInteger()
    @Volatile private var readsAtUpdate = -1
    @Volatile private var sendFailure: Throwable? = null
    @Volatile private var onUpdate: () -> Unit = {}

    private val info get() = ForegroundInfo(42, android.app.Notification(), 0)

    @Before
    fun setUp() {
        ForegroundPromotion.resetForTest()
        ForegroundPromotion.isShown = { _, _ -> true }
        ForegroundServiceStop.send = { _, _ -> sends.incrementAndGet(); sendFailure?.let { throw it } }
        ForegroundServiceStop.drain = { _, _ -> ForegroundServiceStop.Drain.DONE }
        ForegroundServiceStop.recordPresent = { false }
    }

    @After
    fun tearDown() {
        ForegroundPromotion.resetForTest()
        Probe.body = { ListenableWorker.Result.success() }
    }

    private fun probe(): Probe = TestListenableWorkerBuilder<Probe>(context)
        .setForegroundUpdater(
            ForegroundUpdater { _, _, _ ->
                updates.incrementAndGet()
                readsAtUpdate = reads.get()
                onUpdate()
                SettableFuture.create<Void>().also { it.set(null) }
            },
        )
        .build()

    private fun log() = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty()

    private fun promoteOnce(): kotlin.Result<Unit>? = runBlocking {
        var outcome: kotlin.Result<Unit>? = null
        Probe.body = { p -> outcome = p.promotion.promote(info); ListenableWorker.Result.success() }
        probe().doWork()
        outcome
    }

    /** A clock that runs in real time and can be moved forward by [offset]. */
    @Volatile private var offset = 0L
    private fun realClockWithOffset() {
        val t0 = System.nanoTime()
        ForegroundPromotion.clock = { (System.nanoTime() - t0) / 1_000_000L + 10_000L + offset }
    }

    @Test
    fun an_orphaned_service_gets_one_stop_and_the_start_waits_for_a_confirmed_down_in_one_attempt() {
        var sentAtRead = -1
        ForegroundServiceStop.send = { _, _ -> sends.incrementAndGet(); sentAtRead = reads.get() }
        // Up until the STOP is sent; after it, up for two more reads (the main thread is busy), then down.
        ForegroundPromotion.serviceUp = { reads.incrementAndGet().let { n -> sentAtRead < 0 || n <= sentAtRead + 2 } }

        val outcome = promoteOnce()

        assertTrue("the promotion did not go ahead: $outcome", outcome?.isSuccess == true)
        assertEquals("one STOP per attempt", 1, sends.get())
        assertEquals(1, updates.get())
        assertTrue("the START was made before the instance was confirmed down (reads at the start: $readsAtUpdate, at the STOP: $sentAtRead)", readsAtUpdate >= sentAtRead + 4)
        assertTrue(log(), log().contains("a stop was sent and the service went down after"))
    }

    @Test
    fun a_stop_that_cannot_be_sent_with_the_service_still_up_promotes_at_once_and_says_why() {
        sendFailure = IllegalStateException("Not allowed to start service Intent")
        ForegroundPromotion.serviceUp = { reads.incrementAndGet(); true }

        val outcome = promoteOnce()

        assertTrue("the promotion did not go ahead: $outcome", outcome?.isSuccess == true)
        assertEquals(1, sends.get())
        assertEquals(1, updates.get())
        assertTrue(log(), log().contains("the stop could not be sent"))
        assertTrue(log(), log().contains("read UP after it"))
    }

    @Test
    fun a_stop_not_handled_in_time_defers_with_its_cause_and_the_next_attempt_sends_again_and_promotes() {
        var now = 0L
        ForegroundPromotion.clock = { now += 400L; now }
        var handled = false
        // The first STOP is never handled (a stalled main thread); the next attempt's is.
        ForegroundServiceStop.send = { _, _ -> if (sends.incrementAndGet() == 2) handled = true }
        ForegroundPromotion.serviceUp = { reads.incrementAndGet(); !handled }

        val first = promoteOnce()
        val second = promoteOnce()

        assertTrue("the first attempt was not deferred: $first", first?.isDeferredPromotion() == true)
        assertTrue(log(), log().contains("cause=STOP_NOT_HANDLED"))
        assertTrue("the next attempt did not go ahead: $second", second?.isSuccess == true)
        assertEquals("one STOP per attempt", 2, sends.get())
        assertEquals(1, updates.get())
    }

    @Test
    fun a_run_of_ours_in_the_registry_means_no_stop_is_ever_sent() = runBlocking {
        var up = true
        ForegroundPromotion.serviceUp = { up }
        var shown = false
        ForegroundPromotion.isShown = { _, _ -> shown }
        val aPromoted = CompletableDeferred<Unit>()
        // A promotes while the service is down, then ends and waits in its settle (its notification is not seen yet).
        up = false
        Probe.body = { p -> p.promotion.promote(info); aPromoted.complete(Unit); ListenableWorker.Result.success() }
        val a = async(Dispatchers.Default) { probe().doWork() }
        aPromoted.await()
        up = true
        val b = async(Dispatchers.Default) {
            Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
            probe().doWork()
        }

        delay(400)
        assertEquals("a STOP was sent while a run of ours was in the registry", 0, sends.get())
        up = false
        shown = true
        a.await()
        b.await()
        assertEquals(0, sends.get())
        assertEquals(2, updates.get())
    }

    @Test
    fun an_open_cancel_window_means_no_stop_is_sent() = runBlocking {
        realClockWithOffset()
        var up = false
        ForegroundPromotion.serviceUp = { up }
        val aPromoted = CompletableDeferred<Unit>()
        Probe.body = { p -> p.promotion.promote(info); aPromoted.complete(Unit); awaitCancellation() }
        val a = async(Dispatchers.Default) { probe().doWork() }
        aPromoted.await()
        ForegroundPromotion.stopIssued()
        a.cancelAndJoin()
        // The quiet period after A's end has passed; the cancel window (2 s from the stopIssued) is still open.
        offset += ForegroundPromotion.QUIET_MS + 100L
        up = true
        val b = async(Dispatchers.Default) {
            Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
            probe().doWork()
        }

        delay(300)
        assertEquals("a STOP was sent while a cancel of ours was on its way", 0, sends.get())
        up = false
        b.await()
        assertEquals(0, sends.get())
    }

    @Test
    fun a_run_that_returned_within_the_quiet_period_is_waited_for_and_not_stopped() = runBlocking {
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
        probe().doWork()
        var up = true
        ForegroundPromotion.serviceUp = { up }
        val b = async(Dispatchers.Default) { promoteOnce() }

        delay(300)
        up = false
        val outcome = b.await()

        assertTrue("$outcome", outcome?.isSuccess == true)
        assertEquals("a STOP was sent while the returned run's own STOP may not be sent yet", 0, sends.get())
    }

    @Test
    fun a_work_queue_that_does_not_drain_in_time_defers_and_sends_nothing() {
        ForegroundServiceStop.drain = { _, _ -> ForegroundServiceStop.Drain.TIMED_OUT }
        ForegroundPromotion.serviceUp = { true }

        val outcome = promoteOnce()

        assertTrue("$outcome", outcome?.isDeferredPromotion() == true)
        assertEquals("a STOP was sent before WorkManager's queue was drained", 0, sends.get())
        assertEquals(0, updates.get())
        assertTrue(log(), log().contains("cause=WORK_QUEUE_BUSY"))
    }

    @Test
    fun after_the_stop_a_down_instance_waits_until_android_holds_no_record_of_the_service() {
        val checks = AtomicInteger()
        val checksAtUpdate = AtomicInteger(-1)
        onUpdate = { checksAtUpdate.set(checks.get()) }
        ForegroundServiceStop.recordPresent = { checks.incrementAndGet() <= 3 }
        ForegroundPromotion.serviceUp = { reads.incrementAndGet(); sends.get() == 0 }

        val outcome = promoteOnce()

        assertTrue("$outcome", outcome?.isSuccess == true)
        assertTrue("the START was made while a record of the service was still pending (checks: $checksAtUpdate)", checksAtUpdate.get() >= 4)
    }

    @SuppressLint("RestrictedApi")
    @Test
    fun a_stopped_run_that_has_not_returned_does_not_block_once_the_service_is_confirmed_down() = runBlocking {
        var up = false
        ForegroundPromotion.serviceUp = { up }
        // A's notification is never seen: A stays in its settle for MAX_SETTLE_MS after it returns from its body.
        ForegroundPromotion.isShown = { _, _ -> false }
        val aReturned = AtomicBoolean(false)
        val aReturnedAtB = AtomicBoolean(true)
        val aPromoted = CompletableDeferred<Unit>()
        Probe.body = { p ->
            p.promotion.promote(info)
            p.stop(WorkInfo.STOP_REASON_CANCELLED_BY_APP)
            aPromoted.complete(Unit)
            ListenableWorker.Result.success()
        }
        val a = async(Dispatchers.Default) { probe().doWork().also { aReturned.set(true) } }
        aPromoted.await()
        onUpdate = { aReturnedAtB.set(aReturned.get()) }
        up = true
        val b = async(Dispatchers.Default) {
            Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
            probe().doWork()
        }

        delay(100)
        up = false
        a.await()
        b.await()

        assertEquals(2, updates.get())
        assertFalse("B waited for the stopped run to return although the service was confirmed down", aReturnedAtB.get())
        assertEquals(0, sends.get())
    }

    @Test
    fun a_burst_of_cancels_cannot_keep_the_cancel_window_open_past_its_bound() = runBlocking {
        realClockWithOffset()
        ForegroundPromotion.serviceUp = { false }
        val aPromoted = CompletableDeferred<Unit>()
        Probe.body = { p -> p.promotion.promote(info); aPromoted.complete(Unit); awaitCancellation() }
        val a = async(Dispatchers.Default) { probe().doWork() }
        aPromoted.await()
        // One cancel a second for three seconds: each less than CANCEL_TASK_MS after the last, so one burst.
        for (i in 0 until 4) {
            if (i > 0) offset += 1_000L
            ForegroundPromotion.stopIssued()
        }

        var outcome: kotlin.Result<Unit>? = null
        Probe.body = { p -> outcome = p.promotion.promote(info); ListenableWorker.Result.success() }
        val started = System.nanoTime()
        probe().doWork()
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("$outcome", outcome?.isSuccess == true)
        assertTrue("the burst held the window open: B waited $tookMs ms for a run that still holds the service", tookMs < 1_000)
        assertEquals(2, updates.get())
        a.cancelAndJoin()
    }

    @Test
    fun a_run_that_never_went_foreground_stamps_no_end_so_the_next_start_waits_for_nothing() {
        ForegroundServiceStop.drain = { _, _ -> ForegroundServiceStop.Drain.TIMED_OUT }
        ForegroundPromotion.serviceUp = { true }
        assertTrue(promoteOnce()?.isDeferredPromotion() == true)
        // Unreadable now: the quiet period after the last end of a run of ours is the fallback, and no run of ours has ended.
        ForegroundPromotion.serviceUp = { null }

        val started = System.nanoTime()
        val outcome = promoteOnce()
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("$outcome", outcome?.isSuccess == true)
        assertTrue("a deferred run stamped an end, so the next start waited $tookMs ms", tookMs < ForegroundPromotion.QUIET_MS / 2)
    }
}
