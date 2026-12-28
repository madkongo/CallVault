/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.app.Application
import android.content.Context
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkerParameters
import androidx.work.impl.WorkManagerImpl
import com.baba.callvault.testing.IsolatedWorkManagerRule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A promoting worker run by the real WorkManager: its body is looked up by its "t:" tag. */
class RealPromotingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    internal val promotion = ForegroundPromotion(this)

    override suspend fun doWork(): ListenableWorker.Result = promotion.settling { bodies.getValue(tags.first { it.startsWith("t:") }).invoke(this) }

    companion object {
        val bodies = ConcurrentHashMap<String, suspend (RealPromotingWorker) -> ListenableWorker.Result>()
    }
}

/**
 * BabApps #576 r6 (design §6 T16): the join against WorkManager 2.10.0 itself, not the fake world. A joiner's START is queued inside its
 * join section, so even when the joined run ends and Processor drops it right after that section, WorkManager sends no STOP of the
 * foreground service ahead of the joiner's START (§8 F2: setForegroundAsync queues its task before it returns; F3: a run's resolution
 * is queued only after its doWork returned). The STOP probe is faked (refused, unlisted, not restricted: DOWN); Processor is real.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundRealWorkManagerTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val info = ForegroundInfo(42, android.app.Notification(), 0)

    private fun daemon(name: String) = java.util.concurrent.ThreadFactory { r -> Thread(r, name).apply { isDaemon = true } }

    private fun startWorkManager() = workManagerRule.start(
        Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setTaskExecutor(Executors.newSingleThreadExecutor(daemon("t16-task")))
            .setExecutor(Executors.newCachedThreadPool(daemon("t16-work")))
            .build(),
    )

    /** The probe is refused in the background with the record unlisted and no restriction (DOWN); Processor is WorkManager's own. */
    private fun fakeProbeOnly() {
        ForegroundServiceStop.resetForTest()
        ForegroundServiceStop.send = { _, _ -> throw IllegalStateException("Not allowed to start service: app is in background (test)") }
        ForegroundServiceStop.listedRead = { false }
        ForegroundServiceStop.restrictedRead = { false }
        ForegroundServiceStop.instanceUp = { false }
        ForegroundPromotion.isShown = { _, _ -> true }
        ForegroundRegistry.watchScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    /** Runs the main looper (Processor posts there) until [done], for at most 15 s. */
    private fun pumpUntil(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        val pause = CountDownLatch(1)
        while (!done()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for $what")
            shadowOf(Looper.getMainLooper()).idle()
            pause.await(5, TimeUnit.MILLISECONDS)
        }
    }

    private fun startedServiceActions(): List<String?> {
        val app = context as Application
        return generateSequence { shadowOf(app).nextStartedService }.map { it.action }.toList()
    }

    @Test
    fun `T16 with the real WorkManager, a joined run that ends right after the join sends no STOP ahead of the joiner's START`() {
        val wm = startWorkManager()
        fakeProbeOnly()
        val processor = WorkManagerImpl.getInstance(context).processor
        val gateA = CompletableDeferred<Unit>()
        val aPromoted = CompletableDeferred<kotlin.Result<Unit>>()
        val bPromoted = CompletableDeferred<kotlin.Result<Unit>>()
        RealPromotingWorker.bodies["t:a"] = { w ->
            aPromoted.complete(w.promotion.promote(info))
            gateA.await()
            ListenableWorker.Result.success()
        }
        RealPromotingWorker.bodies["t:b"] = { w ->
            bPromoted.complete(w.promotion.promote(info))
            ListenableWorker.Result.success()
        }
        val a = OneTimeWorkRequest.Builder(RealPromotingWorker::class.java).addTag("t:a").build()
        try {
            wm.enqueue(a)
            pumpUntil("A's promotion") { aPromoted.isCompleted }
            assertTrue("A could not promote: ${runBlocking { aPromoted.await() }}", runBlocking { aPromoted.await() }.isSuccess)

            // Right after B's join section: A ends, and B goes on only once Processor has dropped A (A's cleanup has run).
            ForegroundPromotion.afterJoinSectionForTest = {
                gateA.complete(Unit)
                withTimeout(10_000) {
                    while (processor.getRunningWorkSpec(a.id.toString()) != null) delay(5)
                }
            }
            wm.enqueue(OneTimeWorkRequest.Builder(RealPromotingWorker::class.java).addTag("t:b").build())
            pumpUntil("B's promotion") { bPromoted.isCompleted }
            assertTrue("B did not join: ${runBlocking { bPromoted.await() }}", runBlocking { bPromoted.await() }.isSuccess)
        } finally {
            gateA.complete(Unit)
        }

        val actions = startedServiceActions()
        val starts = actions.indices.filter { actions[it] == "ACTION_START_FOREGROUND" }
        assertEquals("not one START each for A and B: $actions", 2, starts.size)
        assertTrue("a STOP was sent ahead of B's START: $actions", actions.subList(0, starts[1]).none { it == ForegroundServiceStop.ACTION_STOP_FOREGROUND })
    }
}
