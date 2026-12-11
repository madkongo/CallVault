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
import androidx.work.WorkInfo
import androidx.work.testing.WorkManagerTestInitHelper
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `KickGuardTest` (r2 N1, the billing case): a kick restarts a request only when every retry it had was a
 * deferral. Each trigger is fired through its real wiring (gate leave, permit release, call end, app start); the kick job
 * then runs the real [TranscriptionKick.kick] against the WorkManager test driver.
 *
 * The summary case ("a summary with only permit deferrals -> kicked") is G10-D's: B builds the transcription side only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KickGuardTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val reasons = mutableListOf<TranscriptionKick.Reason>()

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        QueueTestKit.startWorkManager(workManagerRule, script)
        TranscriptionKick.install(context)
        TranscriptionKick.requester = { _, reason, _ -> reasons += reason }
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    /** Fires every trigger through its wiring, then runs the kick job's body for each reason it asked for. */
    private fun fireEveryTrigger(): Int {
        org.junit.Assert.assertTrue(TranscriptionRunGate.tryEnter(TranscriptionRunGate.Kind.SWEEP))
        TranscriptionRunGate.leave(TranscriptionRunGate.Kind.SWEEP)
        runBlocking { HeavyModelPermit.withPermit(RunToken(RunKind.CLIP, "x.ogg", RunEngine.ON_DEVICE)) {} }
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "not-queued.ogg")
        assertEquals(
            listOf(TranscriptionKick.Reason.GATE_LEAVE, TranscriptionKick.Reason.PERMIT_RELEASE, TranscriptionKick.Reason.CALL_END),
            reasons,
        )
        val byTriggers = reasons.sumOf { runBlocking { TranscriptionKick.kick(context, it) } }
        // App start runs the kick itself, after the prune and the release (§3.7).
        runBlocking { TranscriptionAppStart.run(context) }
        return byTriggers
    }

    @Test
    fun `a cloud tap that retried after a 429 is never kicked, so nothing is uploaded again and its budget stands`() {
        script.next = { Outcome.REAL_FAILURE }
        TranscriptionScheduler.runNow(context, "A.ogg", userRequested = true)
        val before = QueueTestKit.tapInfos(context, "A.ogg").single()
        assertEquals(1, before.runAttemptCount)
        val uploads = script.runs.size

        assertEquals(0, fireEveryTrigger())

        val after = QueueTestKit.tapInfos(context, "A.ogg").single()
        assertEquals("the 429 request was replaced", before.id, after.id)
        assertEquals(WorkInfo.State.ENQUEUED, after.state)
        assertEquals("runAttemptCount (the C70 budget) was reset", 1, after.runAttemptCount)
        assertEquals("a new upload ran before the back-off", uploads, script.runs.size)
    }

    @Test
    fun `a request with only deferral retries is kicked`() {
        script.next = { Outcome.DEFER }
        TranscriptionScheduler.runNow(context, "A.ogg", userRequested = true)
        val before = QueueTestKit.tapInfos(context, "A.ogg").single()
        script.next = { Outcome.SUCCESS }

        assertEquals(1, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE) })

        val after = QueueTestKit.tapInfos(context, "A.ogg").single()
        assertNotEquals(before.id, after.id)
        assertEquals(WorkInfo.State.SUCCEEDED, after.state)
    }

    @Test
    fun `a mixed request, deferrals then a 5xx, is not kicked`() {
        script.next = { attempt -> if (attempt == 0) Outcome.DEFER else Outcome.REAL_FAILURE }
        TranscriptionScheduler.runNow(context, "A.ogg", userRequested = true)
        val first = QueueTestKit.tapInfos(context, "A.ogg").single()
        // The back-off elapses and the second attempt fails for real.
        WorkManagerTestInitHelper.getTestDriver(context)!!.setInitialDelayMet(first.id)
        val before = QueueTestKit.tapInfos(context, "A.ogg").single()
        assertEquals(2, before.runAttemptCount)

        assertEquals(0, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.PERMIT_RELEASE) })

        assertEquals(before.id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
    }

    @Test
    fun `an unreadable deferral count is not kicked`() {
        script.next = { Outcome.DEFER }
        TranscriptionScheduler.runNow(context, "A.ogg", userRequested = true)
        val before = QueueTestKit.tapInfos(context, "A.ogg").single()
        // A value of the wrong type in the store: getInt throws, which is "cannot prove all deferrals".
        context.getSharedPreferences("cv_transcription_deferrals", Context.MODE_PRIVATE).edit()
            .putString(before.id.toString(), "x").commit()

        assertEquals(0, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.APP_START) })

        assertEquals(before.id, QueueTestKit.tapInfos(context, "A.ogg").single().id)
    }

    @Test
    fun `an after-call run with only deferrals is kicked, a real failure is not`() {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        script.next = { Outcome.DEFER }
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "B.ogg")
        driver.setAllConstraintsMet(QueueTestKit.afterCallInfos(context, "B.ogg").single().id)
        script.next = { Outcome.REAL_FAILURE }
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "C.ogg")
        driver.setAllConstraintsMet(QueueTestKit.afterCallInfos(context, "C.ogg").single().id)
        val b = QueueTestKit.afterCallInfos(context, "B.ogg").single()
        val c = QueueTestKit.afterCallInfos(context, "C.ogg").single()
        assertEquals(1, b.runAttemptCount)
        assertEquals(1, c.runAttemptCount)
        script.next = { Outcome.SUCCESS }

        assertEquals(1, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE) })

        assertNotEquals(b.id, QueueTestKit.afterCallInfos(context, "B.ogg").single().id)
        assertEquals(c.id, QueueTestKit.afterCallInfos(context, "C.ogg").single().id)
    }
}
