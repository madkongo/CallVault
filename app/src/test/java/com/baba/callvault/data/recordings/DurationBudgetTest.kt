/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §3.3 "Duration budget" (#386, BabApps #446), `DurationBudgetTest`: one list pass reads at most 20 lengths off the files, and stops
 * at 1500 ms of probing (a fake clock here, never the wall clock); the rest is left to [DurationBackfillWorker], which writes lengths in
 * transactions of 50, checks for a call between batches and skips files whose length could not be read. Which rows need a length is
 * ONE function ([DurationBackfill.rowsToFill] / [DurationBackfill.needsProbe]); the precedence `stored ?: call log` is unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DurationBudgetTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private var probes = 0
    private var clockMs = 0L

    /**
     * This pass's own probe and clock, handed to the one call under test (BabApps #470). Never the static
     * [RecordingsRepository.durationProbe]: the [DurationBackfillWorker] a pass enqueues read that one too, on its own thread, and its
     * probes of the rows left over landed in this counter (20 + 10 = 30, or 15 + 15 = 30), whenever it ran before the assertion.
     */
    private fun seams(costMs: Long) = RecordingsRepository.ListPassSeams(probe = { _, _ -> probes++; clockMs += costMs; 10_000L }, clock = { clockMs })

    /** The backfill a pass enqueues is recorded but does nothing here: these tests are about the list pass, and it must not race them. */
    private val idleBackfill = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? =
            if (workerClassName != DurationBackfillWorker::class.java.name) null
            else object : Worker(appContext, workerParameters) { override fun doWork(): Result = Result.success() }
    }

    private fun row(i: Int, tag: String) = RecordingEntry(
        "20260101_10%04d.000+0200_voip-WhatsApp_$tag.ogg".format(i), localUri = "content://dev/$tag/$i", localSizeBytes = 100L + i, lastModified = 5L,
    )

    @Before
    fun setUp(): Unit = runBlocking {
        // Its own preconditions, whatever an earlier class in the fork left: a leftover WorkManager's waiting work is cancelled and its
        // database closed before a fresh one starts; the catalog is emptied; the failed-probe marks of its rows are reset. The probe
        // and clock are per call ([seams]), so no other class's code, and no backfill worker, can reach this class's counter.
        runCatching { WorkManager.getInstance(context).cancelAllWork().result.get() }
        runCatching { WorkManagerTestInitHelper.closeWorkDatabase() }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            // Both executors synchronous: the list pass's enqueue is done when it returns, under any load or leftover threads.
            context, Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor())
                .setTaskExecutor(SynchronousExecutor()).setWorkerFactory(idleBackfill).build(),
        )
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        clearFailedProbeMarks()
    }

    @After
    fun tearDown(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        clearFailedProbeMarks()
        runCatching { WorkManager.getInstance(context).cancelAllWork().result.get() }
        runCatching { WorkManagerTestInitHelper.closeWorkDatabase() }
    }

    /** The failed-probe marks are process-wide: none of this class's rows may start marked. */
    private fun clearFailedProbeMarks() {
        listOf("count", "time", "fill", "sel").forEach { tag -> (1..120).forEach { DurationBackfill.failedProbes.clear(row(it, tag).displayName) } }
    }

    @Test
    fun `a list pass probes at most 20 files and leaves the rest to the backfill worker`() = runBlocking {
        (1..30).forEach { dao.upsert(row(it, "count")) }

        val listed = RecordingsRepository.listRecordings(context, seams(costMs = 10))

        assertEquals(30, listed.size)
        assertEquals(DurationBackfill.MAX_PROBES_PER_PASS, probes)
        assertTrue(WorkManager.getInstance(context).getWorkInfosForUniqueWork(DurationBackfillWorker.WORK_NAME).get().isNotEmpty())
    }

    @Test
    fun `a list pass stops probing after 1500 ms of probes`() = runBlocking {
        (1..30).forEach { dao.upsert(row(it, "time")) }

        RecordingsRepository.listRecordings(context, seams(costMs = 100))

        assertEquals("1500 ms at 100 ms a probe", 15, probes)
    }

    @Test
    fun `the backfill writes in transactions of 50, skips unreadable files, and stops between batches for a call`() = runBlocking {
        val rows = (1..120).map { row(it, "fill") }
        val writes = ArrayList<Int>()
        DurationBackfill.failedProbes.markFailed(rows[0].displayName, rows[0].localSizeBytes!!, rows[0].lastModified, 0L)

        val all = DurationBackfill.fill(
            context, rows, probe = { 10_000L }, inCall = { false }, isStopped = { false }, nowMs = { 1L }, write = { writes += it.size },
        )

        assertEquals(DurationBackfill.Outcome.DONE, all)
        assertEquals("the marked file is skipped", listOf(50, 50, 19), writes)

        writes.clear()
        val call = DurationBackfill.fill(
            context, rows, probe = { 10_000L }, inCall = { true }, isStopped = { false }, nowMs = { 1L }, write = { writes += it.size },
        )
        assertEquals(DurationBackfill.Outcome.CALL, call)
        assertEquals(listOf(50), writes)
    }

    @Test
    fun `one selection rule - a stored length or a call-log length means no probe, and only a device copy is probed`() {
        assertTrue(DurationBackfill.needsProbe(stored = null, fromCallLog = null, hasLocalCopy = true))
        assertFalse(DurationBackfill.needsProbe(stored = 12L, fromCallLog = null, hasLocalCopy = true))
        assertFalse(DurationBackfill.needsProbe(stored = null, fromCallLog = 30L, hasLocalCopy = true))
        assertFalse("a Drive-only copy would be a network read", DurationBackfill.needsProbe(stored = null, fromCallLog = null, hasLocalCopy = false))
        val rows = listOf(row(1, "sel"), row(2, "sel").copy(durationSeconds = 3L), row(3, "sel").copy(localUri = null, driveUri = "content://d/3"), row(4, "sel"))
        assertEquals(listOf(rows[0].displayName), DurationBackfill.rowsToFill(rows) { if (it.displayName == rows[3].displayName) 40L else null }.map { it.displayName })
    }
}
