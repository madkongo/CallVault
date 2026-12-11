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
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `TapUniqueWorkTest` (§3.1, L6): independent taps; the tags carry the inputs; the kick rebuilds an
 * identical request. Through `runNow`, the WorkManager test driver and a scripted stand-in for the worker.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TapUniqueWorkTest {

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
    }

    @After
    fun tearDown() = QueueTestKit.reset(context)

    @Test
    fun `taps of two recordings are independent requests, and one failing never holds the other back`() {
        script.next = { Outcome.REAL_FAILURE }
        TranscriptionScheduler.runNow(context, "A.ogg", userRequested = true)
        script.next = { Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context, "B.ogg", userRequested = true)

        assertEquals(WorkInfo.State.ENQUEUED, QueueTestKit.tapInfos(context, "A.ogg").single().state)
        assertEquals("B waited behind A's retry", WorkInfo.State.SUCCEEDED, QueueTestKit.tapInfos(context, "B.ogg").single().state)
        assertTrue("a named tap went onto the shared chain", QueueTestKit.infos(context, TranscriptionScheduler.MANUAL_WORK_NAME).isEmpty())
    }

    @Test
    fun `the queue drain keeps the shared name and is tagged as a sweep with no name`() {
        script.next = { Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context)

        val drain = QueueTestKit.infos(context, TranscriptionScheduler.MANUAL_WORK_NAME).single()
        val tags = TranscriptionTags.parse(drain.tags)
        assertEquals(TranscriptionTags.Kind.SWEEP, tags.kind)
        assertEquals(null, tags.name)
    }

    @Test
    fun `a tap's tags carry its kind, name and inputs`() {
        script.next = { Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context, "A.ogg", language = "he", userRequested = true,
            service = com.baba.callvault.transcription.cloud.TranscriptionService.GROQ, requestSeq = 7L)

        val tags = TranscriptionTags.parse(QueueTestKit.tapInfos(context, "A.ogg").single().tags)
        assertEquals(TranscriptionTags.Request(TranscriptionTags.Kind.TAP, "A.ogg", "he", "groq", true, 7L), tags)
    }

    @Test
    fun `the kick rebuilds an identical request`() {
        script.next = { attempt -> if (attempt == 0) Outcome.DEFER else Outcome.SUCCESS }
        TranscriptionScheduler.runNow(context, "A.ogg", language = "he", userRequested = true, requestSeq = 7L)
        val before = QueueTestKit.tapInfos(context, "A.ogg").single()
        assertEquals(1, before.runAttemptCount)

        assertEquals(1, runBlocking { TranscriptionKick.kick(context, TranscriptionKick.Reason.GATE_LEAVE) })

        val after = QueueTestKit.tapInfos(context, "A.ogg").single()
        assertNotEquals(before.id, after.id)
        assertEquals(before.tags, after.tags)
        assertEquals(before.constraints, after.constraints)
        assertEquals("the rebuilt request had other inputs", script.runs.first().second, script.runs.last().second)
    }
}
