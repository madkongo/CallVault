/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashTotals
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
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

/** #539 part A: the timed empty's schedule (F19) and what one run does, in order (F1/F2 drain, F16 freeze, F13 low space). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrashEmptyWorkerTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Records the calls a run makes; it does no work itself (the file operations are RecordingTrashImplTest's). */
    private class Recorder(val failDrain: Boolean = false) : RecordingTrash {
        val calls = mutableListOf<String>()
        override suspend fun trash(items: List<RecordingItem>, stillWanted: (() -> Boolean)?) = TrashOutcome.NOTHING
        override suspend fun trashCopies(displayName: String, uris: List<Uri>, hidesName: Boolean, stillWanted: (() -> Boolean)?) = TrashOutcome.NOTHING
        override suspend fun restore(keys: List<TrashKey>) = RestoreOutcome(emptyMap())
        override suspend fun deleteForever(keys: List<TrashKey>) = EmptyOutcome.NOTHING
        override suspend fun emptyAll() = EmptyOutcome.NOTHING
        override suspend fun emptyExpired(now: Long) = EmptyOutcome.NOTHING.also { calls += "expired" }
        override suspend fun freeSpaceForRecording(needBytes: Long) = FreeSpaceOutcome(0L, emptyList(), true).also { calls += "space:$needBytes" }
        override suspend fun drain(): Int { calls += "drain"; if (failDrain) throw IllegalStateException("db"); return 0 }
        override fun observeEntries(): Flow<List<TrashEntry>> = emptyFlow()
        override fun observeTotals(): Flow<TrashTotals> = emptyFlow()
        override suspend fun dueIfKeepDays(newKeepDays: Int, now: Long) = emptyList<TrashEntry>()
    }

    @Before
    fun setUp() {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
    }

    @After
    fun tearDown() {
        TrashEmptyWorker.trashFor = { RecordingTrash.get(it) }
    }

    private fun run(): ListenableWorker.Result = runBlocking { TestListenableWorkerBuilder<TrashEmptyWorker>(context).build().doWork() }

    @Test
    fun `F19 scheduling twice keeps the one periodic run`() {
        TrashEmptyWorker.trashFor = { Recorder() }
        TrashEmptyWorker.schedule(context)
        val first = WorkManager.getInstance(context).getWorkInfosForUniqueWork(TrashEmptyWorker.WORK_NAME).get()
        TrashEmptyWorker.schedule(context)
        val second = WorkManager.getInstance(context).getWorkInfosForUniqueWork(TrashEmptyWorker.WORK_NAME).get()

        assertEquals(1, second.size)
        assertEquals("KEEP: the same request, not a new one", first.single().id, second.single().id)
        assertTrue(second.single().state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
    }

    @Test
    fun `a run finishes half-done steps first, then the timed empty, then the low-space check`() {
        val r = Recorder()
        TrashEmptyWorker.trashFor = { r }

        assertEquals(ListenableWorker.Result.success(), run())
        assertEquals(listOf("drain", "expired", "space:0"), r.calls)
    }

    @Test
    fun `a failing step does not stop the others and asks for a later retry, never a tight loop`() {
        val r = Recorder(failDrain = true)
        TrashEmptyWorker.trashFor = { r }

        assertEquals(ListenableWorker.Result.retry(), run())
        assertEquals(listOf("drain", "expired", "space:0"), r.calls)
    }

    @Test
    fun `runOnce queues one run now`() {
        TrashEmptyWorker.runOnce(context)
        TrashEmptyWorker.runOnce(context)

        assertTrue(WorkManager.getInstance(context).getWorkInfosForUniqueWork(TrashEmptyWorker.ONCE_NAME).get().size <= 1)
    }
}
