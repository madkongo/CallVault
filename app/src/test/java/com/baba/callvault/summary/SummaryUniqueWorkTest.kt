/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.baba.callvault.summary.SummaryTestKit.Outcome
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.EngineRuns
import com.baba.callvault.transcription.RenameForwarding
import com.baba.callvault.transcription.RunEngine
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.transcription.RunToken
import com.baba.callvault.ui.common.summaryWorkInfos
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Summaries (D) `SummaryUniqueWorkTest` (§6.1, #261, #300, L8, M2): each recording's summary is its own unique work, so
 * failures and Stops are per recording; Stop follows renames; and the 2.5.1 chain still drains and is still seen (the D row of
 * `LegacyWorkTest`/E9). WorkManager's test driver runs a scripted stand-in with the real request, tags and inputs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SummaryUniqueWorkTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = SummaryTestKit.Script()

    @Before
    fun setUp() {
        SummaryTestKit.reset(context)
        SummaryTestKit.startWorkManager(workManagerRule, script)
    }

    @After
    fun tearDown() = SummaryTestKit.reset(context)

    private fun only(name: String) = SummaryTestKit.infos(context, name).single()

    @Test
    fun `one recording's failure never fails another's`() {
        script.byName = { name, attempt ->
            if (name == "A.ogg") (if (attempt == 0) Outcome.DEFER_PERMIT else Outcome.FAIL) else Outcome.SUCCESS
        }
        SummaryScheduler.runNow(context, "A.ogg")
        SummaryScheduler.runNow(context, "B.ogg")

        WorkManagerTestInitHelper.getTestDriver(context)!!.setInitialDelayMet(only("A.ogg").id)

        assertEquals(WorkInfo.State.FAILED, only("A.ogg").state)
        assertEquals(WorkInfo.State.SUCCEEDED, only("B.ogg").state)
    }

    @Test
    fun `each request carries the tags a kick rebuilds it from`() {
        SummaryScheduler.runNow(context, "A.ogg", requestSeq = 7L)
        val tags = only("A.ogg").tags

        assertTrue(SummaryScheduler.TAG_ALL in tags)
        assertTrue(SummaryScheduler.tagFor("A.ogg") in tags)
        assertTrue(SummaryScheduler.MODEL_TAG_PREFIX + SummaryModel.DEFAULT.id in tags)
        assertEquals(SummaryScheduler.Request("A.ogg", SummaryModel.DEFAULT.id, 7L, false), SummaryScheduler.requestOf(tags))
    }

    @Test
    fun `Stop by name follows a rename and reaches only that recording`() = runBlocking {
        SummaryScheduler.runNow(context, "A.ogg")
        SummaryScheduler.runNow(context, "B.ogg")
        RenameForwarding.commit(context, "A.ogg", "A2.ogg")

        SummaryScheduler.stopNow(context, "A2.ogg")

        assertEquals(WorkInfo.State.CANCELLED, only("A.ogg").state)
        assertEquals(WorkInfo.State.ENQUEUED, only("B.ogg").state)
    }

    @Test
    fun `a tap on a renamed recording whose summary waits under its old name queues nothing more`() = runBlocking {
        SummaryScheduler.runNow(context, "A.ogg")
        RenameForwarding.commit(context, "A.ogg", "A2.ogg")

        SummaryScheduler.requestNow(context, "A2.ogg")

        assertTrue("a second summary of the same recording was queued", SummaryTestKit.infos(context, "A2.ogg").isEmpty())
        assertEquals(WorkInfo.State.ENQUEUED, only("A.ogg").state)
    }

    @Test
    fun `the user's Summarise tap starts the store-failure count again`() = runBlocking {
        SummaryStoreFailures.record(context, "A.ogg")
        SummaryStoreFailures.record(context, "A.ogg")

        SummaryScheduler.requestNow(context, "A.ogg")

        assertEquals(1, SummaryStoreFailures.record(context, "A.ogg"))
    }

    // Row 118 (BabApps #528): a tap skipped because an older name is unfinished is not the user's accepted tap.
    @Test
    fun `a tap skipped for an unfinished older name does not reset the store-failure count`() = runBlocking {
        SummaryScheduler.runNow(context, "A.ogg")
        RenameForwarding.commit(context, "A.ogg", "A2.ogg")
        SummaryStoreFailures.record(context, "A.ogg")
        SummaryStoreFailures.record(context, "A2.ogg")

        SummaryScheduler.requestNow(context, "A2.ogg")

        assertTrue("the skip queued nothing", SummaryTestKit.infos(context, "A2.ogg").isEmpty())
        assertEquals("the older name's count is kept", 2, SummaryStoreFailures.record(context, "A.ogg"))
        assertEquals("this name's count is kept", 2, SummaryStoreFailures.record(context, "A2.ogg"))
    }

    @Test
    fun `a Stop of one of two recordings with the same safe name reaches only its own run`() = runBlocking {
        val a = RunToken(RunKind.SUMMARY, "Ann 0501.ogg", RunEngine.LLAMA).also(EngineRuns::register)
        val b = RunToken(RunKind.SUMMARY, "Bob 0502.ogg", RunEngine.LLAMA).also(EngineRuns::register)
        val transcription = RunToken(RunKind.TAP, "Ann 0501.ogg", RunEngine.ON_DEVICE).also(EngineRuns::register)

        SummaryScheduler.stopNow(context, "Ann 0501.ogg")

        assertTrue(a.isInterrupted)
        assertNull(b.interrupt)
        assertNull("a summary Stop reached a transcription", transcription.interrupt)
    }

    @Test
    fun `a 2_5_1 request on the shared chain drains, is seen by the page, and only the page's Stop cancels it`() = runBlocking {
        val legacy = OneTimeWorkRequestBuilder<SummaryWorker>()
            .setInputData(workDataOf(SummaryWorker.KEY_DISPLAY_NAME to "old.ogg", SummaryWorker.KEY_MODEL_ID to SummaryModel.DEFAULT.id))
            .addTag(SummaryScheduler.tagFor("old.ogg"))
            .build()
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniqueWork(SummaryScheduler.LEGACY_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, legacy).result.get()

        assertTrue(summaryWorkInfos(wm).first().any { it.id == legacy.id })
        SummaryScheduler.stopNow(context, "old.ogg")
        assertEquals(WorkInfo.State.ENQUEUED, wm.getWorkInfoById(legacy.id).get()!!.state)
        SummaryScheduler.stopAll(context)
        assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfoById(legacy.id).get()!!.state)

        script.next = { Outcome.SUCCESS }
        val drained = OneTimeWorkRequestBuilder<SummaryWorker>()
            .setInputData(workDataOf(SummaryWorker.KEY_DISPLAY_NAME to "old.ogg"))
            .addTag(SummaryScheduler.tagFor("old.ogg")).build()
        wm.enqueueUniqueWork(SummaryScheduler.LEGACY_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, drained).result.get()
        assertEquals(WorkInfo.State.SUCCEEDED, wm.getWorkInfoById(drained.id).get()!!.state)
    }
}
