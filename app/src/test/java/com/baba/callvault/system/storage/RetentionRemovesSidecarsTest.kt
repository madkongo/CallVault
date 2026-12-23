/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A retention delete takes the sidecars (.md, .json) of every recording whose last copy it deleted, in one batch at the
 * end of the run, and never those of a recording that still has a copy (C41).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetentionRemovesSidecarsTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val gone = "20240101_101010.000+0200_in_0501111111.ogg"
    private val kept = "20240102_101010.000+0200_in_0502222222.ogg"

    private fun local(name: String) = "content://com.example.dev/tree/r/document/$name"

    @Before
    fun setUp(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        prefs.setRecordingFolderUri(null)
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setFileNameTemplate(AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE)
        prefs.setRetentionDriveDays(0)
        prefs.setRetentionLocalDays(7)
        listOf(gone, kept).forEach { n ->
            dao.upsert(RecordingEntry(n, localUri = local(n), localSizeBytes = 500L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        }
        mockkObject(RecordingsRepository)
        mockkObject(RecordingSidecars)
        // Only the first recording's delete reports that its last copy went.
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } answers {
            val uri = secondArg<Uri>()
            if (uri == Uri.parse(local(gone))) thirdArg<MutableCollection<String>>() += gone
            true
        }
        coEvery { RecordingSidecars.deleteOrphanedFor(any(), any()) } returns 0
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        prefs.setRetentionLocalDays(0)
    }

    @Test
    fun `the sweep deletes the sidecars of a recording whose last copy it deleted, once, for the batch`() = runBlocking {
        TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork()

        coVerify(exactly = 1) { RecordingSidecars.deleteOrphanedFor(any(), match { it.toList() == listOf(gone) }) }
    }

    private fun swept() = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().lines().filter { "retention: sweep ran" in it }

    @Test
    fun `701 the sweep's line names what it deleted, up to five and how many more`() = runBlocking {
        TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork()
        assertEquals("${swept()}", 1, swept().size)
        assertTrue(swept().single(), swept().single().contains("stopped=false: ") && "stamp=20240101101010000" in swept().single() && "stamp=20240102101010000" in swept().single())
        val seven = (1..7).map { "2024020${it}_101010.000+0200_in_050$it.ogg" }
        assertEquals("the first five and the rest as a number", 5, "stamp=".toRegex().findAll(com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.RemovalLines.GONE_IN_DRIVE, com.baba.callvault.utils.safelog.Arg.line(com.baba.callvault.data.recordings.RemovedStamps.of(seven))).render()).count())
        assertTrue(com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.RemovalLines.GONE_IN_DRIVE, com.baba.callvault.utils.safelog.Arg.line(com.baba.callvault.data.recordings.RemovedStamps.of(seven))).render().endsWith("+2 more"))
    }

    /** What WorkManager does to a running worker at a stop; its method is hidden from apps. */
    private fun stopNow(worker: androidx.work.ListenableWorker) {
        val stop = androidx.work.ListenableWorker::class.java.methods.single { it.name == "stop" }
        if (stop.parameterCount == 0) stop.invoke(worker) else stop.invoke(worker, androidx.work.WorkInfo.STOP_REASON_USER)
    }

    @Test
    fun `701 a sweep that was stopped after its first deletion still says what it deleted`() = runBlocking {
        val worker = TestListenableWorkerBuilder<RetentionSweepWorker>(context).build()
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } answers { stopNow(worker); true }
        worker.doWork()
        assertEquals("${swept()}", 1, swept().size)
        assertTrue(swept().single(), "(deletedLocal=1 deletedDrive=0 deletedByCap=null," in swept().single() && "stopped=true: stamp=2024010" in swept().single())
    }

    /** WorkManager's real stop: it cancels the coroutine while the first file is being deleted. Returns what the sweep threw. */
    private fun sweepCancelledInItsFirstDeletion(): Throwable? = runBlocking {
        lateinit var job: kotlinx.coroutines.Job
        var thrown: Throwable? = null
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } coAnswers {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { job.cancel(); true } // as the real one: the answer is lost at its return
        }
        val worker = TestListenableWorkerBuilder<RetentionSweepWorker>(context).build()
        job = launch { try { worker.doWork() } catch (t: Throwable) { thrown = t; throw t } }
        job.join()
        thrown
    }

    @Test
    fun `701 a sweep whose work is cancelled in a deletion names that recording once, and the cancellation goes on`() {
        val thrown = sweepCancelledInItsFirstDeletion()
        assertTrue("$thrown", thrown is kotlinx.coroutines.CancellationException)
        coVerify(exactly = 1) { RecordingsRepository.deleteCopy(any(), any(), any()) }
        assertEquals("${swept()}", 1, swept().size)
        assertTrue(swept().single(), "(deletedLocal=1 deletedDrive=0 deletedByCap=null," in swept().single() && "stopped=true: stamp=2024010" in swept().single())
    }

    @Test
    fun `701 a size cap cancelled in its first deletion counts that one`() {
        prefs.setRetentionLocalDays(0)
        prefs.setStorageCapBytes(1L)
        try {
            assertTrue(sweepCancelledInItsFirstDeletion() is kotlinx.coroutines.CancellationException)
            assertEquals("${swept()}", 1, swept().size)
            assertTrue(swept().single(), "(deletedLocal=0 deletedDrive=0 deletedByCap=1," in swept().single() && "stopped=true: stamp=2024010" in swept().single())
        } finally {
            prefs.setStorageCapBytes(0L)
        }
    }
}
