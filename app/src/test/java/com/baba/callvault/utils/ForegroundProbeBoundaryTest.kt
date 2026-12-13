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
import com.baba.callvault.utils.ForegroundFakeWorld.Cmd
import com.baba.callvault.utils.ForegroundPromotion.DeferCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 r6 (design §6 T8, T9, T10, T11, T12): the boundaries of the DOWN probe and the orphan sweep, which hold on any code that
 * does not over-apply them: a refusal of an unlisted record with no restriction is DOWN, a restart with a delay comes up and goes, one
 * probe alone cannot prove a record that handled it, and the sweep sends nothing while a run of ours holds the service or when the record
 * is gone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundProbeBoundaryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val info = ForegroundInfo(42, android.app.Notification(), 0)

    @After
    fun tearDown() = ForegroundTestWorld.reset()

    private fun TestScope.world(): ForegroundFakeWorld = ForegroundFakeWorld(this).also { it.install() }

    private fun deferCause(r: Result<Unit>): DeferCause? = (r.exceptionOrNull() as? PromotionDeferred)?.reason

    /** A run that promoted and works until [gate] opens. */
    private suspend fun ForegroundFakeWorld.promoted(gate: CompletableDeferred<Unit>): Deferred<ListenableWorker.Result> {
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
    fun `T8 a refused probe of an unlisted record is DOWN when the app is not restricted`() = runTest {
        val world = world()
        world.backgroundIdle = true

        assertTrue(world.promoteOnce(info).isSuccess)
        assertEquals(1, world.probeSends)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T9a a restart pending with a delay is brought up by the probe, handles what it holds and goes, then DOWN`() = runTest {
        val world = world()
        world.restartPendingWith(true, Cmd.START, Cmd.STOP)

        assertTrue(world.promoteOnce(info).isSuccess)
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T10b with one probe only, a record that handled it before the read is not proven`() = runTest {
        val world = world()
        ForegroundDownProbe.maxProbes = 1
        world.handleOnSend = 1

        assertEquals(DeferCause.DOWN_NOT_PROVEN, deferCause(world.promoteOnce(info)))
    }

    @Test
    fun `T11b with a run of ours in the registry the app-start watch sends nothing`() = runTest {
        val world = world()
        val gate = CompletableDeferred<Unit>()
        val run = world.promoted(gate)
        val sends = world.probeSends

        ForegroundOrphanSweep.watchAppStart(context, backgroundScope)
        advanceTimeBy(ForegroundPromotion.ORPHAN_WATCH_MS + 1_000)

        assertEquals("a STOP was sent while a run of ours held the service", sends, world.probeSends)
        gate.complete(Unit)
        run.await()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T12b the last run's end sends nothing when the record is gone`() = runTest {
        val world = world()
        val gate = CompletableDeferred<Unit>()
        val run = world.promoted(gate)
        gate.complete(Unit)
        run.await()
        val sends = world.probeSends

        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)

        assertEquals(sends, world.probeSends)
        assertEquals(0, ForegroundRegistry.sizeForTest())
    }
}
