/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.testing.TestListenableWorkerBuilder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576: [ForegroundPromotion] holds a worker's return until the foreground start has settled, on every exit (a result, a
 * throw, a cancellation), for a bounded time, and never for a worker that did not go foreground or whose promotion failed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundPromotionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** What the probe does between the promotion and its end. */
    class Probe(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        internal val promotion = ForegroundPromotion(this)
        override suspend fun doWork(): Result = promotion.settling { body(this) }
        companion object {
            @Volatile var body: suspend (Probe) -> ListenableWorker.Result = { ListenableWorker.Result.success() }
        }
    }

    private val updates = AtomicInteger()
    private var updateFails = false

    @After
    fun tearDown() {
        ForegroundPromotion.resetForTest()
        Probe.body = { ListenableWorker.Result.success() }
    }

    @Test
    fun `the default clock advances in real time even while the test looper is paused, so no wait can run forever`() {
        ForegroundPromotion.resetForTest()
        val before = ForegroundPromotion.clock()
        Thread.sleep(40)
        assertTrue("the default clock stood still: a bounded wait would never end", ForegroundPromotion.clock() - before >= 30)
    }

    private fun probe(): Probe = TestListenableWorkerBuilder<Probe>(context)
        .setForegroundUpdater(
            ForegroundUpdater { _, _, _ ->
                updates.incrementAndGet()
                SettableFuture.create<Void>().also { if (updateFails) it.setException(IllegalStateException("refused")) else it.set(null) }
            },
        )
        .build()

    private val info get() = ForegroundInfo(42, android.app.Notification(), 0)

    @Test
    fun `a run that promotes and ends at once returns only after the notification was seen`() = runBlocking {
        val polls = AtomicInteger()
        ForegroundPromotion.isShown = { _, id -> assertEquals(42, id); polls.incrementAndGet() >= 4 }
        Probe.body = { it.promotion.promote(info); ListenableWorker.Result.success() }

        assertEquals(ListenableWorker.Result.success(), probe().doWork())

        assertEquals("the return did not wait for the notification", 4, polls.get())
        assertEquals(1, updates.get())
    }

    @Test
    fun `a run that never went foreground returns at once and asks nothing`() = runBlocking {
        val polls = AtomicInteger()
        ForegroundPromotion.isShown = { _, _ -> polls.incrementAndGet(); false }

        assertEquals(ListenableWorker.Result.success(), probe().doWork())

        assertEquals(0, polls.get())
    }

    @Test
    fun `a refused promotion starts no service, so nothing is waited for and the refusal is returned`() = runBlocking {
        updateFails = true
        val polls = AtomicInteger()
        ForegroundPromotion.isShown = { _, _ -> polls.incrementAndGet(); false }
        var outcome: kotlin.Result<Unit>? = null
        Probe.body = { outcome = it.promotion.promote(info); ListenableWorker.Result.success() }

        assertEquals(ListenableWorker.Result.success(), probe().doWork())

        assertTrue("the refusal was thrown or hidden", outcome?.isFailure == true)
        assertEquals(0, polls.get())
    }

    @Test
    fun `a throw still settles first, and the throw reaches the caller`() = runBlocking {
        val polls = AtomicInteger()
        ForegroundPromotion.isShown = { _, _ -> polls.incrementAndGet() >= 2 }
        Probe.body = { it.promotion.promote(info); throw IllegalArgumentException("boom") }

        try {
            probe().doWork()
            fail("the throw was swallowed")
        } catch (e: IllegalArgumentException) {
            assertEquals("boom", e.message)
        }

        assertEquals(2, polls.get())
    }

    @Test
    fun `a cancelled run still settles before it ends`() = runBlocking {
        val polls = AtomicInteger()
        ForegroundPromotion.isShown = { _, _ -> polls.incrementAndGet() >= 3 }
        val promoted = CompletableDeferred<Unit>()
        Probe.body = { it.promotion.promote(info); promoted.complete(Unit); awaitCancellation() }
        val run = async(Dispatchers.Default) { probe().doWork() }
        promoted.await()

        run.cancelAndJoin()

        assertEquals("the cancelled run did not wait for the start", 3, polls.get())
    }

    @Test
    fun `the wait is bounded when the notification never shows`() = runBlocking {
        var now = 0L
        ForegroundPromotion.clock = { now }
        ForegroundPromotion.isShown = { _, _ -> now += 1_000L; false }
        Probe.body = { it.promotion.promote(info); ListenableWorker.Result.success() }

        assertEquals(ListenableWorker.Result.success(), probe().doWork())

        assertTrue("waited past the bound: $now", now <= ForegroundPromotion.MAX_SETTLE_MS + 1_000L)
    }

    @Test
    fun `a run that already lasted the bound does not wait again`() = runBlocking {
        var now = 0L
        ForegroundPromotion.clock = { now }
        val polls = AtomicInteger()
        ForegroundPromotion.isShown = { _, _ -> polls.incrementAndGet(); false }
        Probe.body = { it.promotion.promote(info); now += ForegroundPromotion.MAX_SETTLE_MS + 1; ListenableWorker.Result.success() }

        assertEquals(ListenableWorker.Result.success(), probe().doWork())

        assertEquals("a long run waited at its end", 1, polls.get())
    }

    /** A probe whose foreground update never completes by itself: the setForeground call hangs until released. */
    private fun hangingProbe(release: java.util.concurrent.atomic.AtomicReference<SettableFuture<Void>>): Probe =
        TestListenableWorkerBuilder<Probe>(context)
            .setForegroundUpdater(ForegroundUpdater { _, _, _ ->
                updates.incrementAndGet()
                SettableFuture.create<Void>().also { release.set(it) }
            })
            .build()

    @Test
    fun `a cancel inside setForeground still settles, since the service may already be starting`() = runBlocking {
        val polls = AtomicInteger()
        ForegroundPromotion.isShown = { _, _ -> polls.incrementAndGet() >= 2 }
        val future = java.util.concurrent.atomic.AtomicReference<SettableFuture<Void>>()
        val inside = CompletableDeferred<Unit>()
        Probe.body = { p -> inside.complete(Unit); p.promotion.promote(info); ListenableWorker.Result.success() }
        val run = async(Dispatchers.Default) { hangingProbe(future).doWork() }
        inside.await()
        while (updates.get() == 0) kotlinx.coroutines.delay(10)

        run.cancelAndJoin()

        assertTrue("a run cancelled while setForeground was pending did not settle", polls.get() >= 1)
    }

    @Test
    fun `a promotion waits while an earlier promoted run is ending, then goes ahead`() = runBlocking {
        var shown = false
        ForegroundPromotion.isShown = { _, _ -> shown }
        val aPromoted = CompletableDeferred<Unit>()
        Probe.body = { p -> p.promotion.promote(info); aPromoted.complete(Unit); ListenableWorker.Result.success() }
        val a = async(Dispatchers.Default) { probe().doWork() }
        aPromoted.await()
        val updatesAfterA = updates.get()
        val b = async(Dispatchers.Default) {
            Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
            probe().doWork()
        }

        kotlinx.coroutines.delay(400)
        assertEquals("B started its foreground while A was still ending (its STOP is on its way)", updatesAfterA, updates.get())
        shown = true
        a.await()
        b.await()

        assertEquals(updatesAfterA + 1, updates.get())
    }

    @Test
    fun `a promotion joins a worker that is still running, at once`() = runBlocking {
        ForegroundPromotion.isShown = { _, _ -> true }
        val aPromoted = CompletableDeferred<Unit>()
        Probe.body = { p -> p.promotion.promote(info); aPromoted.complete(Unit); awaitCancellation() }
        val a = async(Dispatchers.Default) { probe().doWork() }
        aPromoted.await()
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }

        val started = System.nanoTime()
        probe().doWork()
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("waited ${tookMs} ms for a worker that is still running", tookMs < 500)
        assertEquals(2, updates.get())
        a.cancelAndJoin()
    }

    @Test
    fun `a promotion long after the last run ended does not wait`() = runBlocking {
        var now = 0L
        ForegroundPromotion.clock = { now }
        ForegroundPromotion.isShown = { _, _ -> true }
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
        probe().doWork()
        now += ForegroundPromotion.QUIET_MS

        probe().doWork()

        assertEquals(2, updates.get())
    }

    @Test
    fun `with notifications blocked there is nothing to see and nothing is waited for`() = runBlocking {
        val polls = AtomicInteger()
        ForegroundPromotion.notificationsEnabled = { false }
        ForegroundPromotion.isShown = { _, _ -> polls.incrementAndGet(); false }
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }

        probe().doWork()

        assertEquals(0, polls.get())
    }

    @Test
    fun `a wait that timed out is said in the always-on log, and a wait for an earlier run too`() = runBlocking {
        var now = 0L
        ForegroundPromotion.clock = { now }
        ForegroundPromotion.isShown = { _, _ -> now += 1_000L; false }
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }

        probe().doWork()

        val log = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("foreground start not seen within 3000 ms"))
    }
}
