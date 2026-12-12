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
 * BabApps #576: a gate leave kicks only after a run that did real work, wakes ONE waiting run, and not twice within the minimum
 * gap. A failed or early-exit leave kicks nothing, so a run that cannot start can no longer wake the others into a loop.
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
    fun `a leave with no real work asks for no kick`() {
        val asked = mutableListOf<TranscriptionKick.Reason>()
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { _, reason, _ -> asked += reason }

        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.AFTER_CALL))
        TranscriptionRunGate.leave(TranscriptionRunGate.Kind.AFTER_CALL, null, didRealWork = false)

        assertEquals(emptyList<TranscriptionKick.Reason>(), asked)
    }

    @Test
    fun `a leave after real work asks for a kick`() {
        val asked = mutableListOf<TranscriptionKick.Reason>()
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { _, reason, _ -> asked += reason }

        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.AFTER_CALL))
        TranscriptionRunGate.leave(TranscriptionRunGate.Kind.AFTER_CALL, null, didRealWork = true)

        assertEquals(listOf(TranscriptionKick.Reason.GATE_LEAVE), asked)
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
    fun `a second gate kick inside the minimum gap wakes nothing, and one after it wakes the next`() = runBlocking {
        val a = waitingTap("A.ogg")
        val b = waitingTap("B.ogg")
        script.next = { Outcome.SUCCESS }

        assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))
        now += TranscriptionKick.GATE_KICK_MIN_GAP_MS - 1
        assertEquals("kicked again inside the gap", 0, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))
        assertEquals(1, wokenOf("A.ogg" to a, "B.ogg" to b).size)
        now += 1
        assertEquals(1, TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE))
        assertEquals("both woken in the end", 2, wokenOf("A.ogg" to a, "B.ogg" to b).size)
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
    fun `the real worker that exits early at the missing model leaves without asking for a gate kick`() = runBlocking {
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
