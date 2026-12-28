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
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.testing.TestListenableWorkerBuilder
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 r6 (design S2, §6 T26): the join's Processor read is made before the join lock, never under it, so a Processor read that
 * hangs (Processor's own lock held by a slow task) cannot hold up a cancel of ours, which takes the join lock to mark the runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundJoinLockTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val info = ForegroundInfo(42, android.app.Notification(), 0)
    private val pool = Executors.newCachedThreadPool()

    @After
    fun tearDown() {
        pool.shutdownNow()
        ForegroundTestWorld.reset()
    }

    private fun worker(body: suspend (FakeWorldWorker) -> ListenableWorker.Result): FakeWorldWorker =
        TestListenableWorkerBuilder<FakeWorldWorker>(context)
            .setForegroundUpdater(ForegroundUpdater { _, _, _ -> SettableFuture.create<Void>().also { it.set(null) } })
            .build()
            .also { it.body = body }

    @Test
    fun `T26 a Processor read that hangs never holds the join lock, so a cancel of ours still completes`() {
        ForegroundPromotion.isShown = { _, _ -> true }
        val gateA = CompletableDeferred<Unit>()
        val aPromoted = CompletableDeferred<Result<Unit>>()
        val a = worker {
            aPromoted.complete(it.promotion.promote(info))
            gateA.await()
            ListenableWorker.Result.success()
        }
        val aRun = pool.submit(Callable { runBlocking { a.doWork() } })
        runBlocking { withTimeout(10_000) { assertTrue(aPromoted.await().isSuccess) } }

        // From now on Processor's read of A hangs, as it does while Processor's lock is held by a slow task.
        val release = CountDownLatch(1)
        val inRead = CountDownLatch(1)
        val permissive = ForegroundServiceStop.runningSpec
        ForegroundServiceStop.runningSpec = { c, id ->
            if (id == a.id) {
                inRead.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
            permissive(c, id)
        }
        val bRun = pool.submit(Callable { runBlocking { worker { it.promotion.promote(info); ListenableWorker.Result.success() }.doWork() } })
        try {
            assertTrue("B never read A's spec", inRead.await(10, TimeUnit.SECONDS))
            val op = FakeOperation().also { it.done() }
            val wm = mockk<WorkManager>()
            every { wm.cancelUniqueWork(any()) } returns op
            val cancel = pool.submit(Callable { PromotedWork.cancelUniqueWork(wm, "other") })
            try {
                cancel.get(3, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                fail("a cancel waited on the join lock while a Processor read hung")
            }
        } finally {
            release.countDown()
            gateA.complete(Unit)
        }
        bRun.get(10, TimeUnit.SECONDS)
        aRun.get(10, TimeUnit.SECONDS)
    }
}
