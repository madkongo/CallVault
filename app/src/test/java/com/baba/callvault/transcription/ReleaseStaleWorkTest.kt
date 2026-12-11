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
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import java.util.UUID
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
 * G10 §11 Queue (B) `ReleaseStaleWorkTest`: every §3.4 row, through the real release against the WorkManager test driver
 * and the transcript database (the sweep-RUNNING row through the decision with a RUNNING WorkInfo, which the test driver
 * cannot hold). Untagged legacy work -> keep all (RED); a held record -> keep.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReleaseStaleWorkTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val rows = listOf("n.ogg", "m.ogg", "new.ogg")

    @Before
    fun setUp() {
        QueueTestKit.reset(context, rows = rows)
        QueueTestKit.startWorkManager(workManagerRule)
        rows.forEach { stale(it) }
    }

    @After
    fun tearDown() = QueueTestKit.reset(context, rows = rows)

    private fun stale(name: String) = runBlocking {
        TranscriptDatabase.get(context).transcriptDao().upsertTranscript(TranscriptEntry(displayName = name, state = TranscriptState.QUEUED))
    }

    private fun row(name: String) = runBlocking { TranscriptDatabase.get(context).transcriptDao().findTranscript(name) }

    private fun release() = runBlocking { TranscriptionQueue.releaseStaleWork(context) }

    @Test
    fun `unfinished work tagged with a name keeps that row only`() {
        TranscriptionScheduler.runNow(context, "n.ogg", requiresCharging = true, userRequested = true)

        release()

        assertNotNull(row("n.ogg"))
        assertNull("a row with no work behind it was kept", row("m.ogg"))
    }

    @Test
    fun `work queued under a name that forwards to the row keeps it`() {
        TranscriptionScheduler.runNow(context, "old.ogg", requiresCharging = true, userRequested = true)
        RenameForwarding.commit(context, "old.ogg", "new.ogg")

        release()

        assertNotNull(row("new.ogg"))
        assertNull(row("m.ogg"))
    }

    @Test
    fun `untagged legacy work keeps every row`() {
        // 2.5.1's after-call run: its own unique name, TAG_RUN only, inputs unreadable.
        val legacy = OneTimeWorkRequestBuilder<TranscriptionWorker>()
            .setConstraints(androidx.work.Constraints.Builder().setRequiresCharging(true).build())
            .addTag(TranscriptionScheduler.TAG_RUN).build()
        WorkManager.getInstance(context).enqueueUniqueWork(TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + "x.ogg", androidx.work.ExistingWorkPolicy.KEEP, legacy)

        assertEquals(0, release())

        rows.forEach { assertNotNull("$it was released while work for any name waits", row(it)) }
    }

    @Test
    fun `the queue drain keeps every row`() {
        TranscriptionScheduler.runNow(context, requiresCharging = true)
        assertEquals(0, release())
    }

    @Test
    fun `the sweep or its retry RUNNING keeps every row, and waiting does not`() {
        val running = WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING, setOf(TranscriptionScheduler.TAG_RUN, TranscriptionScheduler.TAG_PERIODIC))
        val retry = WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING, setOf(TranscriptionScheduler.TAG_RUN, TranscriptionTags.SWEEP_RETRY))
        val waiting = WorkInfo(UUID.randomUUID(), WorkInfo.State.ENQUEUED, setOf(TranscriptionScheduler.TAG_RUN, TranscriptionScheduler.TAG_PERIODIC))
        fun decide(work: List<WorkInfo>) = StaleRowRelease.decide(listOf("n.ogg"), work, emptySet(), emptySet()) { setOf(it) }

        assertTrue(decide(listOf(running)) is StaleRowRelease.Decision.KeepAll)
        assertTrue(decide(listOf(retry)) is StaleRowRelease.Decision.KeepAll)
        assertEquals(StaleRowRelease.Decision.KeepSome(emptySet()), decide(listOf(waiting)))
    }

    @Test
    fun `a live run keeps its row`() {
        val token = RunToken(RunKind.TAP, "n.ogg", RunEngine.CLOUD).also(EngineRuns::register)
        try {
            release()
            assertNotNull(row("n.ogg"))
            assertNull(row("m.ogg"))
        } finally {
            EngineRuns.unregister(token)
        }
    }

    @Test
    fun `a held (parked) record keeps its row`() {
        TranscriptionParking.park(context, TranscriptionParking.Parked("n.ogg", null, true, "groq", false))

        release()

        assertNotNull(row("n.ogg"))
        assertNull(row("m.ogg"))
    }

    @Test
    fun `an unread work list keeps every row, with a line`() {
        TranscriptionWorkList.unreadForTest = true

        assertEquals(0, release())

        rows.forEach { assertNotNull(row(it)) }
        assertTrue(QueueTestKit.timeline(context).contains("stale rows kept: work list unread"))
    }

    @Test
    fun `with none of these, the row is released`() {
        assertEquals(rows.size, release())
        rows.forEach { assertNull(row(it)) }
    }
}
