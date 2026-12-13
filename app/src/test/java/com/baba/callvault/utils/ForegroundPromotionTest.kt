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

    /** How many times the service state had been read when the last foreground start was made. */
    @Volatile private var readsAtUpdate = -1
    private val readCount = AtomicInteger()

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
                readsAtUpdate = readCount.get()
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

    // ---- BabApps #576 round 3

    private fun log() = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty()

    /** Run A: promotes, settles at once (its notification is shown) and ends. */
    private fun runAtoEnd() = runBlocking {
        ForegroundPromotion.isShown = { _, _ -> true }
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
        probe().doWork()
    }

    @Test
    fun `WorkManager's service instance exists with the meaning the wait relies on`() {
        val method = androidx.work.impl.foreground.SystemForegroundService::class.java.getMethod("getInstance")
        assertTrue("getInstance is no longer public static", java.lang.reflect.Modifier.isStatic(method.modifiers))
        assertEquals("no service has been started in a unit test", false, ForegroundPromotion.serviceUp())
    }

    @Test
    fun `a promotion waits while the service is up with no run holding it, and goes ahead when it is down`() = runBlocking {
        runAtoEnd()
        val updatesAfterA = updates.get()
        var up = true
        ForegroundPromotion.serviceUp = { up }
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
        val b = async(Dispatchers.Default) { probe().doWork() }

        kotlinx.coroutines.delay(300)
        assertEquals("B queued its START while the service was still going down", updatesAfterA, updates.get())
        up = false
        b.await()

        assertEquals(updatesAfterA + 1, updates.get())
    }

    @Test
    fun `a service that stays up costs a bounded wait, then the promotion is deferred, nothing is started and the always-on line says so`() = runBlocking {
        runAtoEnd()
        var now = 0L
        ForegroundPromotion.clock = { now += 400L; now }
        ForegroundPromotion.serviceUp = { true }
        var outcome: kotlin.Result<Unit>? = null
        Probe.body = { p -> outcome = p.promotion.promote(info); ListenableWorker.Result.success() }
        val before = updates.get()

        probe().doWork()

        assertEquals("a START was queued behind the STOP that was still on its way", before, updates.get())
        assertTrue("the deferral was not returned as one: $outcome", outcome?.isDeferredPromotion() == true)
        assertTrue(log(), log().contains("foreground start deferred after"))
        assertEquals("a deferred run stayed in the registry", 0, ForegroundPromotion.liveCountForTest())
    }

    @Test
    fun `a refusal is not a deferral, and a deferral is not a refusal`() = runBlocking {
        updateFails = true
        var outcome: kotlin.Result<Unit>? = null
        Probe.body = { p -> outcome = p.promotion.promote(info); ListenableWorker.Result.success() }

        probe().doWork()

        assertTrue(outcome?.isFailure == true)
        assertTrue("a refusal was reported as a deferral", outcome?.isDeferredPromotion() == false)
    }

    @Test
    fun `after a deferral the run's next promotion looks once without waiting, goes ahead when the service is down, and says nothing more`() = runBlocking {
        runAtoEnd()
        var now = 0L
        ForegroundPromotion.clock = { now += 400L; now }
        var up = true
        val reads = AtomicInteger()
        ForegroundPromotion.serviceUp = { reads.incrementAndGet(); up }
        val results = mutableListOf<kotlin.Result<Unit>>()
        Probe.body = { p ->
            results += p.promotion.promote(info)
            val readsAfterFirst = reads.get()
            results += p.promotion.promote(info)
            assertTrue("a later promotion waited again: ${reads.get() - readsAfterFirst} reads", reads.get() - readsAfterFirst <= 2)
            up = false
            results += p.promotion.promote(info)
            ListenableWorker.Result.success()
        }
        val before = updates.get()

        probe().doWork()

        assertTrue(results[0].isDeferredPromotion())
        assertTrue(results[1].isDeferredPromotion())
        assertTrue("the third promotion did not go ahead with the service down: ${results[2]}", results[2].isSuccess)
        assertEquals(before + 1, updates.get())
        assertEquals("told for every attempt", 1, Regex("foreground start deferred after").findAll(log()).count())
    }

    @Test
    fun `a service that reads down once after it was seen up is read again before the run goes ahead`() = runBlocking {
        runAtoEnd()
        readCount.set(0)
        // up, then ONE down read (a stale static), then up again, and only then down for good.
        ForegroundPromotion.serviceUp = { readCount.incrementAndGet().let { n -> n <= 1 || n == 3 } }
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }

        probe().doWork()

        assertTrue("went ahead on the first down read (reads at that moment: $readsAtUpdate)", readsAtUpdate >= 5)
    }

    @Test
    fun `with the service down a promotion does not wait at all, whatever the quiet period`() = runBlocking {
        runAtoEnd()
        ForegroundPromotion.serviceUp = { false }
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
        val started = System.nanoTime()

        probe().doWork()

        assertTrue("waited for a quiet period although the service was down", (System.nanoTime() - started) / 1_000_000 < 500)
    }

    @Test
    fun `when the service state cannot be read the quiet period after the last return is the fallback`() = runBlocking {
        var now = 0L
        ForegroundPromotion.clock = { now }
        ForegroundPromotion.serviceUp = { null }
        runAtoEnd()
        val updatesAfterA = updates.get()
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
        val b = async(Dispatchers.Default) { probe().doWork() }

        kotlinx.coroutines.delay(300)
        assertEquals("the quiet period was ignored", updatesAfterA, updates.get())
        now += ForegroundPromotion.QUIET_MS
        b.await()

        assertEquals(updatesAfterA + 1, updates.get())
    }

    @Test
    fun `a run stamps its end before it leaves the registry, so a promoter never sees neither`() = runBlocking {
        var liveWhenStamped = -1
        ForegroundPromotion.isShown = { _, _ -> true }
        var stamping = false
        ForegroundPromotion.clock = { if (stamping) liveWhenStamped = ForegroundPromotion.liveCountForTest(); 0L }
        Probe.body = { p ->
            p.promotion.promote(info)
            stamping = true
            ListenableWorker.Result.success()
        }

        probe().doWork()

        assertEquals("the end was stamped after the run had left the registry", 1, liveWhenStamped)
    }

    @Test
    fun `a run promoted before our own cancel is not joined until it winds down`() = runBlocking {
        ForegroundPromotion.isShown = { _, _ -> true }
        val aPromoted = CompletableDeferred<Unit>()
        Probe.body = { p -> p.promotion.promote(info); aPromoted.complete(Unit); awaitCancellation() }
        val a = async(Dispatchers.Default) { probe().doWork() }
        aPromoted.await()
        val updatesAfterA = updates.get()
        // The cancel is issued (queued on WorkManager's executor) but the worker has not been told yet.
        ForegroundPromotion.stopIssued()
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
        val b = async(Dispatchers.Default) { probe().doWork() }

        kotlinx.coroutines.delay(300)
        assertEquals("B joined a run whose cancel was already queued", updatesAfterA, updates.get())
        a.cancelAndJoin()
        b.await()

        assertEquals(updatesAfterA + 1, updates.get())
    }

    @Test
    fun `a cancel that never reaches a run does not keep a promotion waiting past the bound`() = runBlocking {
        var now = 0L
        ForegroundPromotion.clock = { now }
        ForegroundPromotion.isShown = { _, _ -> true }
        val aPromoted = CompletableDeferred<Unit>()
        Probe.body = { p -> p.promotion.promote(info); aPromoted.complete(Unit); awaitCancellation() }
        val a = async(Dispatchers.Default) { probe().doWork() }
        aPromoted.await()
        ForegroundPromotion.stopIssued()
        now += ForegroundPromotion.CANCEL_TASK_MS + 1
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }
        val before = updates.get()

        probe().doWork()

        assertEquals("an unrelated cancel held the promotion", before + 1, updates.get())
        a.cancelAndJoin()
    }

    @Test
    fun `a later promotion of a run that already holds the service does not wait again`() = runBlocking {
        Probe.body = { p ->
            p.promotion.promote(info)
            // The service is up now, with this very run holding it: the progress update must not wait for it to go down.
            ForegroundPromotion.serviceUp = { true }
            val started = System.nanoTime()
            p.promotion.promote(info)
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("a progress update waited ${tookMs} ms", tookMs < 500)
            ListenableWorker.Result.success()
        }
        ForegroundPromotion.isShown = { _, _ -> true }

        probe().doWork()

        assertEquals(2, updates.get())
    }

    @Test
    fun `a blocked channel returns without the settle wait, tells it once and never says the start was not seen`() = runBlocking {
        val polls = AtomicInteger()
        ForegroundPromotion.channelBlocked = { _, _ -> true }
        ForegroundPromotion.isShown = { _, _ -> polls.incrementAndGet(); false }
        Probe.body = { p -> p.promotion.promote(info); ListenableWorker.Result.success() }

        probe().doWork()
        probe().doWork()

        assertEquals(0, polls.get())
        val text = log()
        assertTrue(text, text.contains("foreground notification not on screen (reason=CHANNEL_BLOCKED)"))
        assertEquals("told more than once", 1, Regex("not on screen \\(reason=CHANNEL_BLOCKED\\)").findAll(text).count())
        assertTrue(text, !text.contains("foreground start not seen"))
    }

    @Test
    fun `a notification dismissed while its service is up ends the wait early with its own line`() = runBlocking {
        var up = false
        ForegroundPromotion.serviceUp = { up }
        ForegroundPromotion.isShown = { _, _ -> false }
        Probe.body = { p -> p.promotion.promote(info); up = true; ListenableWorker.Result.success() }
        val started = System.nanoTime()

        probe().doWork()

        assertTrue("paid the whole settle wait for a dismissed notification", (System.nanoTime() - started) / 1_000_000 < ForegroundPromotion.MAX_SETTLE_MS)
        val text = log()
        assertTrue(text, text.contains("foreground notification not on screen (reason=DISMISSED)"))
        assertTrue(text, !text.contains("foreground start not seen"))
    }

    @Test
    fun `a tagged notification with the same id is not the foreground notification`() {
        assertTrue(ForegroundPromotion.isOurs(42, null, 42))
        assertTrue("a tagged notification ended the wait", !ForegroundPromotion.isOurs(42, "someone-else", 42))
        assertTrue(!ForegroundPromotion.isOurs(43, null, 42))
    }

    @Test
    fun `the default check reads the notification manager and ignores a tagged one of the same id`() {
        ForegroundPromotion.resetForTest()
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(android.app.NotificationChannel("t", "t", android.app.NotificationManager.IMPORTANCE_LOW))
        val n = android.app.Notification.Builder(context, "t").setSmallIcon(android.R.drawable.ic_dialog_info).build()
        manager.notify("tagged", 4801, n)

        assertTrue("a tagged notification counted", !ForegroundPromotion.isShown(context, 4801))

        manager.notify(4801, n)
        assertTrue(ForegroundPromotion.isShown(context, 4801))
        manager.cancelAll()
    }
}
