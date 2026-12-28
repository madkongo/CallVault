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
import androidx.work.ListenableWorker
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 r6 (design D8, S10, S11, §6 T11, T12): a foreground service with no run of ours behind it (a restart after a death, a
 * late NOTIFY) gets one STOP probe of our own, at app start and when the last run's entry stops owing, and never while a run of ours
 * holds the service.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundOrphanSweepTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val info = ForegroundInfo(42, android.app.Notification(), 0)

    @After
    fun tearDown() = ForegroundTestWorld.reset()

    private fun log() = UsbDebuggingEvents.readForReport(context).orEmpty()

    private fun TestScope.world(): ForegroundFakeWorld = ForegroundFakeWorld(this).also { it.install() }

    /** A run that promoted and works until [gate] opens. */
    private suspend fun ForegroundFakeWorld.promoted(gate: CompletableDeferred<Unit>): kotlinx.coroutines.Deferred<ListenableWorker.Result> {
        val outcome = CompletableDeferred<Result<Unit>>()
        val w = worker {
            outcome.complete(it.promotion.promote(info))
            gate.await()
            ListenableWorker.Result.success()
        }
        val run = run(w)
        assertTrue(outcome.await().isSuccess)
        return run
    }

    @Test
    fun `T11 app start with a restarted orphan sends one STOP and says APP_START`() = runTest {
        val world = world()
        // The system restarted the service into this process: its instance is set, its record is live, and no run of ours is behind it.
        world.live = true
        world.startRequested = true
        world.instanceSet = true

        ForegroundOrphanSweep.watchAppStart(context, backgroundScope)
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)

        assertEquals(1, world.probeSends)
        assertFalse("the orphan is still up", world.live)
        assertTrue(log(), log().contains("(trigger=APP_START)"))
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T12 the last run's end sweeps a record left up with no run, LAST_RUN_END`() = runTest {
        val world = world()
        val gate = CompletableDeferred<Unit>()
        val run = world.promoted(gate)
        gate.complete(Unit)
        run.await()
        advanceTimeBy(50)
        val sends = world.probeSends
        // A late NOTIFY brought an instance up after the run's own STOP: no run of ours is behind it.
        world.live = true
        world.startRequested = true

        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)

        assertEquals(sends + 1, world.probeSends)
        assertFalse("the orphan is still up", world.live)
        assertTrue(log(), log().contains("(trigger=LAST_RUN_END)"))
        assertEquals(emptyList<String>(), world.crashes)
    }

    private suspend fun TestScope.endWithPendingStop(): ForegroundFakeWorld {
        val world = world()
        val gate = CompletableDeferred<Unit>()
        val run = world.promoted(gate)
        world.mainPaused = true
        world.serialPaused = true
        gate.complete(Unit)
        run.await()
        advanceTimeBy(1)
        world.releaseSerial()
        advanceTimeBy(ForegroundPromotion.POLL_MS)
        assertTrue(ForegroundFakeWorld.Cmd.STOP in world.pending)
        return world
    }

    @Test
    fun ownStopClearsWithoutOrphanProbe() = runTest {
        val world = endWithPendingStop()
        advanceTimeBy(50)
        world.mainPaused = false
        world.handleAll()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(1, world.probeSends) // only the first promotion
        assertFalse(log(), log().contains("(trigger=LAST_RUN_END)"))
    }

    @Test
    fun stuckSweepReportsOutcome() = runTest {
        endWithPendingStop()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertTrue(log(), log().contains("(trigger=LAST_RUN_END)"))
        assertTrue(log(), log().contains("STOP_NOT_HANDLED"))
    }

    @Test
    fun successorCanPromoteWhileSweepWaits() = runTest {
        val world = endWithPendingStop()
        // Keep the cleanup STOP pending regardless of when the sweep first sends. Only B's own
        // probe releases the service thread, so a sweep holding the lock consumes B's budget.
        advanceTimeBy(ForegroundPromotion.POLL_MS)
        assertTrue(world.probeSends > 1)
        assertTrue(world.live)
        world.beforeProbeSend = { world.mainPaused = false }
        val started = testScheduler.currentTime
        val outcome = world.promoteOnce(info)
        assertTrue(outcome.toString(), outcome.isSuccess)
        assertTrue(testScheduler.currentTime - started < 3 * ForegroundPromotion.POLL_MS)
        assertTrue(world.crashes.isEmpty())
    }
}
