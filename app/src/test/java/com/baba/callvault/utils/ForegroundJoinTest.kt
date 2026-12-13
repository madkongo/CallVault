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
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.ForegroundFakeWorld.Cmd
import com.baba.callvault.utils.ForegroundPromotion.DeferCause
import com.baba.callvault.utils.ForegroundPromotion.NotPromotedCause
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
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
 * BabApps #576 r6 (design §6 T1–T7, T13–T15, T25): a START is queued only by a join onto a run whose own START reached Processor's map,
 * or after no run of ours owes a STOP and the probe proved the record down. Each test runs the real promotion against the fake world's
 * record, Processor and serial executor, with the crash oracle (a STOP's stopSelf while a START owes startForeground).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundJoinTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val info = ForegroundInfo(42, android.app.Notification(), 0)

    @After
    fun tearDown() = ForegroundTestWorld.reset()

    private fun log() = UsbDebuggingEvents.readForReport(context).orEmpty()

    private class Run(val worker: FakeWorldWorker, val result: Deferred<ListenableWorker.Result>)

    /** A run that promotes (a first promotion: the probe proves the record down) and then works until [gate] opens. */
    private suspend fun ForegroundFakeWorld.promoted(gate: CompletableDeferred<Unit>, constrained: Boolean = false): Run {
        val outcome = CompletableDeferred<Result<Unit>>()
        val w = worker(constrained) {
            outcome.complete(it.promotion.promote(info))
            gate.await()
            ListenableWorker.Result.success()
        }
        val result = run(w)
        val first = outcome.await()
        assertTrue("the first run could not promote: $first", first.isSuccess)
        return Run(w, result)
    }

    /** A run whose body only promotes; its outcome. */
    private fun ForegroundFakeWorld.promoter(outcome: CompletableDeferred<Result<Unit>>, constrained: Boolean = false): Run {
        val w = worker(constrained) {
            outcome.complete(it.promotion.promote(info))
            ListenableWorker.Result.success()
        }
        return Run(w, run(w))
    }

    private fun TestScope.world(): ForegroundFakeWorld = ForegroundFakeWorld(this).also { it.install() }

    private fun deferCause(r: Result<Unit>): DeferCause? = (r.exceptionOrNull() as? PromotionDeferred)?.reason

    private fun notPromotedCause(r: Result<Unit>): NotPromotedCause? = (r.exceptionOrNull() as? NotPromoted)?.reason

    @Test
    fun `T1 a run joins a running promoted run at once, with no probe and no STOP`() = runTest {
        val world = world()
        val gateA = CompletableDeferred<Unit>()
        val a = world.promoted(gateA)
        val probes = world.probeSends
        val stops = world.sent.count { it == Cmd.STOP }
        val updates = world.updates

        val bOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(bOutcome).result.await()

        assertTrue("B was not promoted: ${bOutcome.await()}", bOutcome.await().isSuccess)
        assertEquals("B probed instead of joining A", probes, world.probeSends)
        assertEquals("a STOP was sent while A held the service", stops, world.sent.count { it == Cmd.STOP })
        assertEquals(updates + 1, world.updates)
        gateA.complete(Unit)
        a.result.await()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T2 a run that has returned is never joined, the promoter waits until Processor dropped it, then probes`() = runTest {
        val world = world()
        val gateA = CompletableDeferred<Unit>()
        val a = world.promoted(gateA)
        world.serialPaused = true
        gateA.complete(Unit)
        a.result.await()
        assertTrue("A's resolution already ran", a.worker.id in world.running)

        val bOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(bOutcome)
        advanceTimeBy(1_000)
        world.releaseSerial()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)

        assertTrue("B did not promote once A was gone: ${bOutcome.await()}", bOutcome.await().isSuccess)
        assertEquals(emptyList<String>(), world.crashes)
        assertFalse("B's START was sent while Processor still held A", a.worker.id in world.startsSeenWith.last())
    }

    @Test
    fun `T3 a refused START still owes, so the next promoter waits until Processor dropped the refused run`() = runTest {
        val world = world()
        world.fgsRefused = true
        val gateA = CompletableDeferred<Unit>()
        val aOutcome = CompletableDeferred<Result<Unit>>()
        val a = world.worker {
            aOutcome.complete(it.promotion.promote(info))
            gateA.await()
            ListenableWorker.Result.success()
        }
        val aRun = world.run(a)
        assertTrue("the refusal was not returned: ${aOutcome.await()}", aOutcome.await().exceptionOrNull() is android.app.ForegroundServiceStartNotAllowedException)
        world.fgsRefused = false
        world.serialPaused = true
        gateA.complete(Unit)
        aRun.await()

        val bOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(bOutcome)
        advanceTimeBy(1_000)
        world.releaseSerial()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)

        assertTrue("B did not promote once the refused run was gone: ${bOutcome.await()}", bOutcome.await().isSuccess)
        assertEquals(emptyList<String>(), world.crashes)
        assertFalse("B's START was sent while Processor still held the refused run", a.id in world.startsSeenWith.last())
    }

    @Test
    fun `T3b a run whose START failed before the map put is never joined`() = runTest {
        val world = world()
        val gateZ = CompletableDeferred<Unit>()
        val z = world.promoted(gateZ)
        val gateB = CompletableDeferred<Unit>()
        val bOutcome = CompletableDeferred<Result<Unit>>()
        val b = world.worker {
            bOutcome.complete(it.promotion.promote(info))
            gateB.await()
            ListenableWorker.Result.success()
        }
        // B's row is deleted (an APPEND_OR_REPLACE onto a cancelled leaf) before its START task reads it.
        world.rows.remove(b.id)
        val bRun = world.run(b)
        assertTrue("B's failure was not returned: ${bOutcome.await()}", bOutcome.await().exceptionOrNull() is IllegalStateException)
        assertEquals(ForegroundRegistry.StartState.NOT_IN_MAP, ForegroundRegistry.entryForTest(b.id)?.start)
        world.serialPaused = true
        gateZ.complete(Unit)
        z.result.await()

        val cOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(cOutcome)
        advanceTimeBy(1_000)
        gateB.complete(Unit)
        bRun.await()
        world.releaseSerial()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)

        assertTrue("C did not promote once Z and B were gone: ${cOutcome.await()}", cOutcome.await().isSuccess)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T4 the joiner's START is queued inside its join section, so it runs before the joined run's resolution`() = runTest {
        val world = world()
        val gateA = CompletableDeferred<Unit>()
        val a = world.promoted(gateA)
        world.serialPaused = true
        // Right after B's join section: A ends and its resolution is queued, as fast as WorkManager can.
        ForegroundPromotion.afterJoinSectionForTest = {
            gateA.complete(Unit)
            a.result.await()
        }
        val probes = world.probeSends

        val bOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(bOutcome)
        advanceTimeBy(500)
        world.releaseSerial()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)

        assertTrue("B did not promote: ${bOutcome.await()}", bOutcome.await().isSuccess)
        assertEquals("B did not join", probes, world.probeSends)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T6 a run with a cancel of ours in flight is not joined until the cancel's operation completed`() = runTest {
        val world = world()
        val gateA = CompletableDeferred<Unit>()
        val a = world.promoted(gateA)
        val wm = mockk<WorkManager>()
        val ops = List(4) { FakeOperation() }
        var next = 0
        every { wm.cancelUniqueWork(any()) } answers { ops[next++] }
        // Three cancels 1 s apart whose tasks ran, then a fourth while A is live, its task not run yet.
        repeat(3) {
            PromotedWork.cancelUniqueWork(wm, "other")
            ops[it].done()
            advanceTimeBy(1_000)
        }
        PromotedWork.cancelUniqueWork(wm, "other")
        val updates = world.updates

        val bOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(bOutcome).result.await()
        assertEquals("B joined a run our cancel may reach", DeferCause.CANCEL_IN_FLIGHT, deferCause(bOutcome.await()))
        assertEquals(updates, world.updates)

        ops[3].done()
        val cOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(cOutcome).result.await()
        assertTrue("C did not join once the cancel completed: ${cOutcome.await()}", cOutcome.await().isSuccess)

        // A REPLACE cancels the running run too: it marks.
        val replace = FakeOperation()
        every { wm.enqueueUniqueWork(any<String>(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>()) } returns replace
        PromotedWork.enqueueUnique(wm, "other", ExistingWorkPolicy.REPLACE, OneTimeWorkRequest.Builder(FakeWorldWorker::class.java).build())
        val dOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(dOutcome).result.await()
        assertEquals(DeferCause.CANCEL_IN_FLIGHT, deferCause(dOutcome.await()))
        replace.done()
        gateA.complete(Unit)
        a.result.await()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T7 a constrained run is never joined, since its constraint STOP can be queued ahead of any START`() = runTest {
        val world = world()
        val gateA = CompletableDeferred<Unit>()
        val a = world.promoted(gateA, constrained = true)
        val probes = world.probeSends
        world.serialPaused = true
        // The charger is unplugged: WorkManager's dispatcher queues the stop on the serial executor (§8 F20), which no check of ours sees.
        world.serial.execute {
            a.worker.stop(androidx.work.WorkInfo.STOP_REASON_CONSTRAINT_CHARGING)
            world.cleanUp(a.worker)
        }

        val bOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(bOutcome)
        advanceTimeBy(1_000)
        world.releaseSerial()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)

        assertTrue("B did not promote once A was stopped: ${bOutcome.await()}", bOutcome.await().isSuccess)
        assertTrue("B's START came without a probe", world.probeSends > probes)
        assertEquals(emptyList<String>(), world.crashes)
        gateA.complete(Unit)
        a.result.await()
    }

    @Test
    fun `T16c a run stopped between the owes read and the join lock is not joined, so the promoter waits for its cleanup and probes`() = runTest {
        val world = world()
        val gateA = CompletableDeferred<Unit>()
        val a = world.promoted(gateA)
        val probes = world.probeSends
        world.serialPaused = true
        var first = true
        ForegroundPromotion.beforeJoinLockForTest = {
            if (first) {
                first = false
                // WorkManager stops A (a stop that is not a cancel of ours): stopped now, its cleanup queued on the serial executor (§8 F27).
                a.worker.stop(androidx.work.WorkInfo.STOP_REASON_CANCELLED_BY_APP)
                world.serial.execute { world.cleanUp(a.worker) }
            }
        }

        val bOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(bOutcome)
        advanceTimeBy(1_000)
        world.releaseSerial()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)

        assertTrue("B did not promote once A was gone: ${bOutcome.await()}", bOutcome.await().isSuccess)
        assertTrue("B joined a stopped run", world.probeSends > probes)
        assertEquals(emptyList<String>(), world.crashes)
        gateA.complete(Unit)
        a.result.await()
    }

    @Test
    fun `T13 an entry that owes past the watcher's bound is kept until a read finds it not owing, and blocks meanwhile`() = runTest {
        val world = world()
        val gateA = CompletableDeferred<Unit>()
        val a = world.promoted(gateA)
        world.serialPaused = true
        gateA.complete(Unit)
        a.result.await()
        advanceTimeBy(ForegroundPromotion.OWED_WATCH_MS + 1_000)
        assertEquals("the watcher dropped an entry that still owes", 1, ForegroundRegistry.sizeForTest())

        val bOutcome = CompletableDeferred<Result<Unit>>()
        world.promoter(bOutcome)
        advanceTimeBy(ForegroundPromotion.ATTEMPT_BUDGET_MS + 500)
        assertTrue("B is still waiting past its budget", bOutcome.isCompleted)
        assertEquals(DeferCause.OWED_STOP, deferCause(bOutcome.await()))

        world.releaseSerial()
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertTrue(world.promoteOnce(info).isSuccess)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T13b a rerun with the same id does not keep the stopped run's entry owing`() = runTest {
        val world = world()
        val gateX = CompletableDeferred<Unit>()
        val x = world.promoted(gateX)
        val again = CompletableDeferred<Result<Unit>>()
        val x2 = world.worker(id = x.worker.id, begin = false) {
            again.complete(it.promotion.promote(info))
            ListenableWorker.Result.success()
        }
        // X is stopped and cleaned up, and its rerun is running before X's watcher reads anything.
        world.serial.execute {
            x.worker.stop(androidx.work.WorkInfo.STOP_REASON_CONSTRAINT_CHARGING)
            world.cleanUp(x.worker)
            world.begin(x2)
        }
        gateX.complete(Unit)
        x.result.await()

        world.run(x2).await()

        assertTrue("the rerun was held by the stopped run's entry: ${again.await()}", again.await().isSuccess)
        assertFalse(log(), log().contains("cause=OWED_STOP"))
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T14 five deferrals in a row, then the decision that would defer carries on without the foreground, and a START resets the count`() = runTest {
        val world = world()
        // Every probe STOP stays unhandled: STOP_NOT_HANDLED at each attempt's budget.
        world.mainPaused = true
        repeat(ForegroundPromotion.DEFER_LIMIT) {
            assertEquals(DeferCause.STOP_NOT_HANDLED, deferCause(world.promoteOnce(info)))
        }
        assertEquals(NotPromotedCause.DEFER_LIMIT, notPromotedCause(world.promoteOnce(info)))
        assertEquals("a START was queued", 0, world.updates)
        assertTrue(log(), log().contains("foreground start not made (cause=DEFER_LIMIT)"))

        world.mainPaused = false
        world.handleAll()
        assertTrue(world.promoteOnce(info).isSuccess)
        advanceTimeBy(ForegroundFakeWorld.SETTLE_MS)
        assertEquals(0, ForegroundPromotion.deferralsInRowForTest())

        world.mainPaused = true
        repeat(ForegroundPromotion.DEFER_LIMIT) {
            assertEquals("the count was not reset by the START", DeferCause.STOP_NOT_HANDLED, deferCause(world.promoteOnce(info)))
        }
        assertEquals(NotPromotedCause.DEFER_LIMIT, notPromotedCause(world.promoteOnce(info)))
        assertEquals(emptyList<String>(), world.crashes)
    }

    @Test
    fun `T15 a Processor that cannot be read latches SEAM_MISSING for the process, with no STOP and no START`() = runTest {
        val world = world()
        ForegroundServiceStop.runningSpec = { _, _ -> throw LinkageError("Processor changed") }
        assertEquals(NotPromotedCause.SEAM_MISSING, notPromotedCause(world.promoteOnce(info)))

        ForegroundServiceStop.runningSpec = { _, id -> world.running[id] }
        assertEquals("the missing seam was not latched for the process", NotPromotedCause.SEAM_MISSING, notPromotedCause(world.promoteOnce(info)))
        assertEquals(0, world.probeSends)
        assertEquals(0, world.updates)
        assertEquals(1, Regex("foreground start not made \\(cause=SEAM_MISSING\\)").findAll(log()).count())
    }

    @Test
    fun `T15b a stop that lands before the Processor read is this run's STOPPED, and the next run promotes`() = runTest {
        val world = world()
        val outcome = CompletableDeferred<Result<Unit>>()
        val w = world.worker(begin = false) {
            outcome.complete(it.promotion.promote(info))
            ListenableWorker.Result.success()
        }
        // The stop's cleanup ran between S1's isStopped check and the read: no spec, and the run is stopped.
        ForegroundServiceStop.runningSpec = { _, id ->
            if (id == w.id) w.stop(androidx.work.WorkInfo.STOP_REASON_CANCELLED_BY_APP)
            world.running[id]
        }
        world.run(w).await()
        assertEquals(NotPromotedCause.STOPPED, notPromotedCause(outcome.await()))

        ForegroundServiceStop.runningSpec = { _, id -> world.running[id] }
        assertTrue("a stop race was latched for the process", world.promoteOnce(info).isSuccess)
    }

    @Test
    fun `T15c a null spec while not stopped is SEAM_MISSING for this run only`() = runTest {
        val world = world()
        val outcome = CompletableDeferred<Result<Unit>>()
        val w = world.worker(begin = false) {
            outcome.complete(it.promotion.promote(info))
            ListenableWorker.Result.success()
        }
        world.run(w).await()
        assertEquals(NotPromotedCause.SEAM_MISSING, notPromotedCause(outcome.await()))

        assertTrue("a null spec was latched for the process", world.promoteOnce(info).isSuccess)
    }

    @Test
    fun `T25 a stopped run's later promote sends no update`() = runTest {
        val world = world()
        val second = CompletableDeferred<Result<Unit>>()
        val w = world.worker {
            assertTrue(it.promotion.promote(info).isSuccess)
            it.stop(androidx.work.WorkInfo.STOP_REASON_CANCELLED_BY_APP)
            second.complete(it.promotion.promote(info))
            ListenableWorker.Result.success()
        }
        world.run(w).await()

        assertEquals("a stopped run sent a notification update", 1, world.updates)
        assertEquals(NotPromotedCause.STOPPED, notPromotedCause(second.await()))
    }

    @Test
    fun `T25b a run decides once, so after a deferral every later call returns it at once with no probe and no wait`() = runTest {
        val world = world()
        world.mainPaused = true
        val w = world.worker {
            assertEquals(DeferCause.STOP_NOT_HANDLED, deferCause(it.promotion.promote(info)))
            val sends = world.probeSends
            val at = testScheduler.currentTime
            repeat(100) { _ -> assertEquals(DeferCause.STOP_NOT_HANDLED, deferCause(it.promotion.promote(info))) }
            assertEquals("a later call probed again", sends, world.probeSends)
            assertEquals("a later call waited", at, testScheduler.currentTime)
            ListenableWorker.Result.success()
        }
        world.run(w).await()
        assertEquals(1, ForegroundPromotion.deferralsInRowForTest())
    }

    @Test
    fun cancelDuringOwesReadBlocksUpdate() = runTest {
        val world = world()
        val gate = CompletableDeferred<Unit>()
        val run = world.promoted(gate)
        val wm = mockk<WorkManager>()
        val cancel = FakeOperation()
        every { wm.cancelWorkById(run.worker.id) } returns cancel
        val read = ForegroundServiceStop.runningSpec
        ForegroundServiceStop.runningSpec = { c, id ->
            val spec = read(c, id)
            ForegroundServiceStop.runningSpec = read
            PromotedWork.cancelWorkById(wm, id)
            spec
        }

        run.worker.promotion.promote(info)
        assertEquals(1, world.updates)
        assertEquals(1, world.sent.count { it == Cmd.NOTIFY })
        cancel.done()
        assertTrue(run.worker.promotion.promote(info).isSuccess)
        assertEquals(2, world.updates)
        gate.complete(Unit)
        run.result.await()
    }
}
