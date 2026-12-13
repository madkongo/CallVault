/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576: every gate leave kicks, wakes ONE waiting run (a waiting tap before an after-call run), and not twice within the
 * minimum gap: a leave inside the gap is DELAYED to its end, never dropped, and the check and the stamp of the gap are one atomic
 * step. A run that cannot start ends before the gate, so it no longer wakes the others into a loop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GateLeaveKickPolicyTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private var now = 1_000_000L

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        QueueTestKit.startWorkManager(workManagerRule, script)
        TranscriptionKick.gateClock = { now }
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    /** A tap that was refused once (a deferral with [cause]) and waits on WorkManager's back-off. */
    private fun waitingTap(name: String, cause: TranscriptionDeferrals.Cause = TranscriptionDeferrals.Cause.BUSY): WorkInfo {
        script.cause = cause
        script.next = { attempt -> if (attempt == 0) Outcome.DEFER else Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context, name, userRequested = true)
        return QueueTestKit.tapInfos(context, name).single().also { script.next = { Outcome.DEFER } }
    }

    private fun wokenOf(vararg before: Pair<String, WorkInfo>): List<String> =
        before.filter { (name, info) -> QueueTestKit.tapInfos(context, name).single().id != info.id }.map { it.first }

    @Test
    fun `every leave asks for a kick, one that did no work too`() {
        val asked = mutableListOf<TranscriptionKick.Reason>()
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { _, reason, _ -> asked += reason }

        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.AFTER_CALL))
        TranscriptionRunGate.leave(TranscriptionRunGate.Kind.AFTER_CALL, null)

        assertEquals(listOf(TranscriptionKick.Reason.GATE_LEAVE), asked)
    }

    @Test
    fun `a run that takes the gate and finds nothing to transcribe still kicks when it leaves`() = runBlocking {
        val model = com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT
        val file = java.io.File(com.baba.callvault.transcription.model.ModelRepository.modelsDir(context), model.fileName)
        file.parentFile?.mkdirs()
        java.io.RandomAccessFile(file, "rw").use { it.setLength(model.sizeBytes) }
        val asked = mutableListOf<TranscriptionKick.Reason>()
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { _, reason, _ -> asked += reason }
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        val sweep = TestListenableWorkerBuilder<TranscriptionWorker>(context).build()

        try {
            assertEquals(ListenableWorker.Result.success(), sweep.doWork())
        } finally {
            file.delete()
        }

        assertEquals("the gate leave of a run with an empty queue did not kick: $asked", listOf(TranscriptionKick.Reason.GATE_LEAVE), asked)
    }

    @Test
    fun `a gate leave wakes one waiting run, not all of them`() = runBlocking {
        val a = waitingTap("A.ogg")
        val b = waitingTap("B.ogg")
        script.next = { Outcome.SUCCESS }

        assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))

        assertEquals("one run woken", 1, wokenOf("A.ogg" to a, "B.ogg" to b).size)
    }

    @Test
    fun `a second gate kick inside the minimum gap is delayed to the end of the gap, not dropped, and one after it wakes the next`() = runBlocking {
        val a = waitingTap("A.ogg")
        val b = waitingTap("B.ogg")
        script.next = { Outcome.SUCCESS }
        val delayed = mutableListOf<Long>()
        TranscriptionKick.delayedRequester = { _, ms -> delayed += ms; true }

        assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))
        now += TranscriptionKick.GATE_KICK_MIN_GAP_MS - 1_000
        assertEquals("kicked again inside the gap", 0, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))
        assertEquals("the second kick was dropped, not delayed", listOf(1_000L), delayed)
        assertTrue(QueueTestKit.timeline(context).contains("gate-leave kick delayed 1000 ms"))
        assertEquals(1, wokenOf("A.ogg" to a, "B.ogg" to b).size)
        now += 1_000
        assertEquals("the delayed kick, when it runs", 1, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))
        assertEquals("both woken in the end", 2, wokenOf("A.ogg" to a, "B.ogg" to b).size)
    }

    /** Stands in for the delayed kick while it is RUNNING: it asks for its successor, as a late kick that found the gap taken does, then stays running until released. */
    class RunningDelayedKick(context: Context, params: androidx.work.WorkerParameters) : androidx.work.CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            asked = TranscriptionKick.enqueueDelayed(applicationContext, 5_000L)
            enqueued.countDown()
            release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            return Result.success()
        }

        companion object {
            @Volatile var asked = false
            @Volatile var enqueued = java.util.concurrent.CountDownLatch(1)
            @Volatile var release = java.util.concurrent.CountDownLatch(1)
        }
    }

    @Test
    fun `a delayed kick that asks for its successor while it is RUNNING gets it, queued behind itself, never dropped`() {
        RunningDelayedKick.enqueued = java.util.concurrent.CountDownLatch(1)
        RunningDelayedKick.release = java.util.concurrent.CountDownLatch(1)
        val running = androidx.work.OneTimeWorkRequestBuilder<RunningDelayedKick>().setInitialDelay(1, java.util.concurrent.TimeUnit.SECONDS).build()
        androidx.work.WorkManager.getInstance(context)
            .enqueueUniqueWork(TranscriptionKick.JOB_NAME_DELAYED, androidx.work.ExistingWorkPolicy.KEEP, running)

        // Doze: it starts late, and while it runs it asks for its successor. Driven from its own thread so a synchronous test executor cannot block this one.
        val driver = Thread { workManagerRule.testDriver.setInitialDelayMet(running.id) }.apply { isDaemon = true; start() }
        try {
            assertTrue(RunningDelayedKick.enqueued.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val members = QueueTestKit.infos(context, TranscriptionKick.JOB_NAME_DELAYED)
            assertTrue("the successor was dropped while the delayed kick ran: ${members.map { it.state }}", members.any { it.id != running.id && !it.state.isFinished })
        } finally {
            RunningDelayedKick.release.countDown()
            driver.join(10_000)
        }
    }

    @Test
    fun `the delayed kick, when it starts, is no longer waiting, so the next leave inside the gap queues the next one`() = runBlocking {
        waitingTap("A.ogg")
        waitingTap("B.ogg")
        script.next = { Outcome.SUCCESS }
        var asked = 0
        TranscriptionKick.delayedRequester = { _, _ -> asked++; true }
        TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE)
        TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE)
        assertEquals(1, asked)

        TranscriptionKick.delayedKickStarted()
        TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE)

        assertEquals("the stale mark of a kick that already started suppressed its successor", 2, asked)
    }

    @Test
    fun `a delayed kick that could not be queued is told, leaves the mark unset, and the next leave tries again`() = runBlocking {
        waitingTap("A.ogg")
        waitingTap("B.ogg")
        script.next = { Outcome.SUCCESS }
        var asked = 0
        TranscriptionKick.delayedRequester = { _, _ -> asked++; false }
        TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE)

        TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE)
        TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE)

        assertEquals("a failed enqueue suppressed the next attempt", 2, asked)
        val log = QueueTestKit.timeline(context)
        assertTrue(log.contains("gate-leave kick NOT delayed"))
        assertTrue("said delayed although nothing was queued", !log.contains("gate-leave kick delayed"))
    }

    @Test
    fun `several leaves inside one gap queue one delayed kick, not one each`() = runBlocking {
        waitingTap("A.ogg")
        waitingTap("B.ogg")
        script.next = { Outcome.SUCCESS }
        val delayed = mutableListOf<Long>()
        TranscriptionKick.delayedRequester = { _, ms -> delayed += ms; true }
        TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE)

        repeat(5) { TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE) }

        assertEquals(1, delayed.size)
    }

    @Test
    fun `two gate leaves at the same moment wake one run between them`() = runBlocking {
        waitingTap("A.ogg")
        waitingTap("B.ogg")
        waitingTap("C.ogg")
        script.next = { Outcome.SUCCESS }
        TranscriptionKick.delayedRequester = { _, _ -> true }

        val woken = (1..4).map { async(Dispatchers.Default) { TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE) } }
            .map { it.await() }

        assertEquals("the gap check and its stamp are not one step: $woken", 1, woken.sum())
    }

    @Test
    fun `a waiting tap is woken before an after-call run`() = runBlocking {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        TranscriptionWorker.afterCallSimSkip = { _, _, _ -> false }
        script.cause = TranscriptionDeferrals.Cause.BUSY
        script.next = { attempt -> if (attempt == 0) Outcome.DEFER else Outcome.SUCCESS }
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "AC.ogg")
        val afterCall = QueueTestKit.afterCallInfos(context, "AC.ogg").single()
        val tap = waitingTap("T.ogg")
        script.next = { Outcome.SUCCESS }

        assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))

        assertTrue("the tap was not the one woken", QueueTestKit.tapInfos(context, "T.ogg").single().id != tap.id)
        assertEquals("the after-call run was woken before the tap", afterCall.id, QueueTestKit.afterCallInfos(context, "AC.ogg").single().id)
    }

    @Test
    fun `the gap binds a gate leave only, a call-end kick still wakes its own run`() = runBlocking {
        val a = waitingTap("A.ogg")
        val b = waitingTap("B.ogg", TranscriptionDeferrals.Cause.YIELD)
        script.next = { Outcome.SUCCESS }
        assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))

        assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.CALL_END))

        assertEquals(listOf("A.ogg", "B.ogg"), wokenOf("A.ogg" to a, "B.ogg" to b))
    }

    @Test
    fun `a gate kick that woke nothing does not start the gap`() = runBlocking {
        assertEquals(0, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))
        waitingTap("A.ogg")
        script.next = { Outcome.SUCCESS }

        assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))
    }

    @Test
    fun `a run deferred for an unread store is not kicked while the delete-stamp read still fails, and is once it answers`() = runBlocking {
        val a = waitingTap("A.ogg", TranscriptionDeferrals.Cause.STORE_UNREAD)
        script.next = { Outcome.SUCCESS }
        TranscriptionKick.stampsRead = { false }

        assertEquals("rebuilt while its own read still failed", 0, TranscriptionKick.kick(context, TranscriptionKick.Reason.APP_START))
        assertEquals(a.id, QueueTestKit.tapInfos(context, "A.ogg").single().id)

        TranscriptionKick.stampsRead = { true }
        assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.APP_START))
    }

    @Test
    fun `a run that ends at the missing model never takes the gate, so it asks for no gate kick`() = runBlocking {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        TranscriptionWorker.afterCallSimSkip = { _, _, _ -> false }
        val asked = mutableListOf<TranscriptionKick.Reason>()
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { _, reason, _ -> asked += reason }
        val worker = TestListenableWorkerBuilder<TranscriptionWorker>(context)
            .setInputData(workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to "a.ogg", TranscriptionWorker.KEY_AFTER_CALL to true))
            .build()

        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertTrue("a run that could not start woke the others: $asked", TranscriptionKick.Reason.GATE_LEAVE !in asked)
        assertEquals(TranscriptionParking.HoldReason.MODEL, TranscriptionParking.all(context).single().holdReason)
    }
}
