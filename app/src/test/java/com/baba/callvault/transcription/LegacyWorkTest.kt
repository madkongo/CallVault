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
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 Queue (B) `LegacyWorkTest` (§3.10, M1): a WorkManager test DB seeded with 2.5.1-shaped requests (no kind or name
 * tags, the old unique names) -> rows kept, legacy chains read, the upgrade line once, and a recording's Stop does not cancel
 * the legacy chain.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LegacyWorkTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val rows = listOf("a.ogg", "b.ogg")
    private val charging = Constraints.Builder().setRequiresCharging(true).build()

    @Before
    fun setUp() {
        QueueTestKit.reset(context, rows = rows)
        QueueTestKit.startWorkManager(workManagerRule)
        runBlocking {
            rows.forEach {
                TranscriptDatabase.get(context).transcriptDao().upsertTranscript(TranscriptEntry(displayName = it, state = TranscriptState.QUEUED))
            }
        }
    }

    @After
    fun tearDown() = QueueTestKit.reset(context, rows = rows)

    /** 2.5.1's shapes: TAG_RUN only, inputs in Data, the old unique names. */
    private fun seedTap(name: String) = enqueueLegacy(TranscriptionScheduler.MANUAL_WORK_NAME, name, ExistingWorkPolicy.APPEND_OR_REPLACE)

    private fun seedAfterCall(name: String) = enqueueLegacy(TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + name, name, ExistingWorkPolicy.KEEP)

    private fun enqueueLegacy(unique: String, name: String, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<TranscriptionWorker>()
            .setInputData(workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to name))
            .setConstraints(charging)
            .addTag(TranscriptionScheduler.TAG_RUN)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(unique, policy, request)
    }

    private fun seedSummary() {
        val request = OneTimeWorkRequestBuilder<TranscriptionWorker>().setConstraints(charging).build()
        WorkManager.getInstance(context).enqueueUniqueWork("cv_summary_now", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    private fun row(name: String) = runBlocking { TranscriptDatabase.get(context).transcriptDao().findTranscript(name) }

    @Test
    fun `a legacy after-call run keeps every stale row`() {
        seedAfterCall("x.ogg")

        runBlocking { TranscriptionQueue.releaseStaleWork(context) }

        rows.forEach { assertNotNull("$it was released while 2.5.1 work for any name waits", row(it)) }
    }

    @Test
    fun `the upgrade line counts the legacy work once`() {
        seedTap("a.ogg")
        seedAfterCall("x.ogg")
        seedSummary()
        LegacyTranscriptionWork.versionCode = { 20722 }

        assertEquals("legacy transcription work found: 1 tap, 1 after-call, 1 summary", LegacyTranscriptionWork.reportOnce(context))
        assertEquals("the line was written twice for one upgrade", null, LegacyTranscriptionWork.reportOnce(context))
        assertTrue(QueueTestKit.timeline(context).contains("legacy transcription work found: 1 tap, 1 after-call, 1 summary"))
    }

    @Test
    fun `the legacy chains are still read by the pill's work names`() {
        seedTap("a.ogg")
        // The pill watches TAG_RUN and the old tap chain by name; a 2.5.1 tap is on both.
        val tagged = WorkManager.getInstance(context).getWorkInfosByTag(TranscriptionScheduler.TAG_RUN).get()
        assertEquals(1, tagged.size)
        assertEquals(tagged.single().id, QueueTestKit.infos(context, TranscriptionScheduler.MANUAL_WORK_NAME).single().id)
    }

    @Test
    fun `a recording's Stop does not cancel the legacy chain, and the pill's does`() = runBlocking {
        seedTap("a.ogg")
        seedTap("b.ogg")

        TranscriptionScheduler.stopNow(context, "a.ogg")

        val chain = QueueTestKit.infos(context, TranscriptionScheduler.MANUAL_WORK_NAME)
        assertEquals("the shared 2.5.1 chain was cut by one recording's Stop", 2, chain.count { !it.state.isFinished })
        assertNotNull("b's row was released while its legacy run waits", row("b.ogg"))

        TranscriptionScheduler.stopNow(context)

        assertTrue(QueueTestKit.infos(context, TranscriptionScheduler.MANUAL_WORK_NAME).all { it.state == WorkInfo.State.CANCELLED })
        assertNull(row("b.ogg"))
    }
}
