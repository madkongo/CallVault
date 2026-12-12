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
import androidx.work.workDataOf
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `KickTest` (§3.9, H9): gate leave -> refused tap kicked (with its back-off reset); UNREAD -> nothing;
 * a RUNNING race -> `SystemStop(KICK)`, resumable. The trigger is wired through the real gate and the kick job.
 *
 * "permit release -> waiting summary REPLACEd" is G10-D's (the summaries' tags and work); B wires the permit trigger,
 * proved in [KickGuardTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KickTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        QueueTestKit.startWorkManager(workManagerRule, script)
        FakeNativeAbort.install()
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    private companion object {
        /** How long the test lets the racing Stop run inside the window; not a timing assertion. */
        const val WINDOW_MS = 2_000L
    }

    /** A tap the gate refused (a deferral) and left on WorkManager's LINEAR back-off. */
    private fun refusedTap(name: String): WorkInfo {
        script.next = { attempt -> if (attempt == 0) Outcome.DEFER else Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context, name, userRequested = true)
        return QueueTestKit.tapInfos(context, name).single().also {
            assertEquals(1, it.runAttemptCount)
            script.next = { Outcome.SUCCESS } // what the request does once it may run
        }
    }

    @Test
    fun `a gate leave kicks the refused tap at once, with its back-off reset`() {
        val before = refusedTap("A.ogg")
        val reasons = mutableListOf<TranscriptionKick.Reason>()
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { _, reason, _ -> reasons += reason }

        assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.SWEEP))
        TranscriptionRunGate.leave(TranscriptionRunGate.Kind.SWEEP)
        assertEquals(listOf(TranscriptionKick.Reason.GATE_LEAVE), reasons)
        // The kick job's own body, as WorkManager runs it.
        val job = androidx.work.testing.TestListenableWorkerBuilder<TranscriptionKickWorker>(context)
            .setInputData(workDataOf(TranscriptionKick.KEY_REASON to reasons.single().name)).build()
        assertEquals(ListenableWorker.Result.success(), runBlocking { job.doWork() })

        val after = QueueTestKit.tapInfos(context, "A.ogg").single()
        assertNotEquals(before.id, after.id)
        assertEquals(WorkInfo.State.SUCCEEDED, after.state)
        // WorkManager counts an attempt when a run starts; the rebuilt request's only run started at attempt 0.
        assertEquals("the back-off was not reset", listOf(0, 0), script.attempts)
    }

    @Test
    fun `an unread work list kicks nothing`() {
        val before = refusedTap("A.ogg")
        TranscriptionWorkList.unreadForTest = true

        assertEquals(0, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE) })

        TranscriptionWorkList.unreadForTest = false
        assertEquals(before.id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
        assertTrue(QueueTestKit.timeline(context).contains("kick skipped: work list unread"))
    }

    @Test
    fun `a request that turned RUNNING before the replace ends as a resumable system stop`() {
        val before = refusedTap("A.ogg")
        // It started between the read and the REPLACE: its run has a token.
        val token = RunToken(RunKind.TAP, "A.ogg", RunEngine.ON_DEVICE, workId = before.id).also(EngineRuns::register)

        assertEquals(1, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE) })

        assertEquals(Interrupt.SystemStop(TranscriptionKick.KICK), token.interrupt)
        assertFalse("a kick read as a user Stop", token.isTerminal)
    }

    @Test
    fun `a pill Stop that comes while a kick rebuilds a tap wins`() = runBlocking {
        refusedTap("T.ogg")
        script.next = { Outcome.DEFER } // the rebuilt request would wait again: only the Stop can end it
        var stop: kotlinx.coroutines.Job? = null
        // The Stop lands in the window between the kick's re-read and its REPLACE (r2 L2).
        TranscriptionKick.beforeReplace = {
            stop = com.baba.callvault.ProcessScope.scope.launch { TranscriptionScheduler.stopNow(context) }
            // Lets the Stop run, or shows the order lock holding it; a bound, not a timing assertion.
            kotlinx.coroutines.withTimeoutOrNull(WINDOW_MS) { stop!!.join() }
        }

        TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE)
        stop?.join()

        assertTrue("a tap rebuilt by the kick outlived the Stop", QueueTestKit.tapInfos(context, "T.ogg").all { it.state.isFinished })
    }

    @Test
    fun `a deferral with no recorded cause is never kicked`() {
        val id = refusedTap("A.ogg").id
        // A count with no cause (an r1-era entry, or one that cannot be read): it cannot prove what it waited for.
        context.getSharedPreferences("cv_transcription_deferrals", Context.MODE_PRIVATE).edit().remove("cause:$id").commit()

        assertEquals(0, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.APP_START) })
        assertEquals(id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
    }

    @Test
    fun `a request never retried is not kicked`() {
        script.next = { Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context, "A.ogg", requiresCharging = true, userRequested = true)
        val before = QueueTestKit.tapInfos(context, "A.ogg").single()

        assertEquals(0, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.APP_START) })

        assertEquals(before.id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
    }
}
