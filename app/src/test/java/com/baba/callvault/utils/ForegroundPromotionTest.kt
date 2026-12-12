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
}
