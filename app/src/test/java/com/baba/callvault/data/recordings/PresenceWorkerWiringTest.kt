/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.DrivePresencePass.Network
import com.baba.callvault.data.recordings.FakePresenceCopier.Answer
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.DriveCopyProtocol.Presence
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §3.1 (BabApps #446), `PresenceWorkerWiringTest`: the real [DrivePresenceWorker] (TestListenableWorkerBuilder) with a fake copier.
 * A pass forgets a Drive-only copy proven gone; a copier that dies is retried (linear 30 min) at most 3 times, then the run ends as a
 * success and the next list load enqueues again. The two enqueue paths are one unique `cv_drive_presence` work (KEEP), and a list
 * load within the stamps does not enqueue.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PresenceWorkerWiringTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val copier = FakePresenceCopier()
    private val gone = "20260101_101010.000+0200_in_0501111111.ogg"
    private val goneUri = "content://drive.test/tree/root/document/$gone"

    @Before
    fun setUp(): Unit = runBlocking {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        DrivePresenceStamps.clearForTest(context)
        AppPreferences(context).setDriveFolderUri("content://drive.test/tree/root".toUri())
        dao.upsert(RecordingEntry(gone, driveUri = goneUri, driveSizeBytes = 9L, lastModified = 5L, origin = RecordingOrigin.RECORDED))
        DrivePresenceWorker.copierFactory = { copier.factory()() }
        DrivePresenceWorker.networkProbe = { Network(validated = true, unmetered = true) }
        copier.listing = listOf("someone-else.ogg")
        copier.answers[goneUri] = Answer.Of(Presence.GONE)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        DrivePresenceWorker.copierFactory = null
        DrivePresenceWorker.networkProbe = null
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        AppPreferences(context).setDriveFolderUri(null)
    }

    private fun worker(attempt: Int = 0) =
        TestListenableWorkerBuilder<DrivePresenceWorker>(context).setRunAttemptCount(attempt).build()

    @Test
    fun `the worker runs a pass through the copier and forgets a Drive-only copy proven gone`() = runBlocking {
        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertNull(dao.findByName(gone))
        assertEquals(listOf(goneUri), copier.presenceCalls())
        assertTrue("the copier is let go at the end", copier.closed >= 1)
    }

    @Test
    fun `a copier that dies is retried at most three times`() = runBlocking {
        copier.listDies = true

        assertEquals(ListenableWorker.Result.retry(), worker(0).doWork())
        assertEquals(ListenableWorker.Result.retry(), worker(2).doWork())
        assertEquals("the fourth run gives up until the next list load", ListenableWorker.Result.success(), worker(3).doWork())
    }

    @Test
    fun `a pull replaces a pass waiting in its retry back-off, a list load keeps it`() {
        assertTrue(DrivePresenceWorker.enqueueIfDue(context))
        val wm = WorkManager.getInstance(context)
        val queued = wm.getWorkInfosForUniqueWork(DrivePresenceWorker.WORK_NAME).get().single { !it.state.isFinished }.id
        DrivePresenceStamps.clearForTest(context)

        DrivePresenceWorker.enqueueIfDue(context)
        assertEquals("KEEP for an automatic trigger", queued, wm.getWorkInfosForUniqueWork(DrivePresenceWorker.WORK_NAME).get().single { !it.state.isFinished }.id)

        DrivePresenceWorker.enqueueNow(context)
        val now = wm.getWorkInfosForUniqueWork(DrivePresenceWorker.WORK_NAME).get().single { !it.state.isFinished }.id
        assertTrue("REPLACE for the user's pull: a new pass, now", now != queued)
    }

    @Test
    fun `a list load and a pull share one unique work, and a list load inside the stamps does not enqueue`() {
        assertTrue(DrivePresenceWorker.enqueueIfDue(context))
        DrivePresenceWorker.enqueueNow(context)
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(DrivePresenceWorker.WORK_NAME).get()
        assertEquals("one unique work, not two", 1, infos.count { !it.state.isFinished })

        DrivePresenceStamps.recordAttempt(context, System.currentTimeMillis())
        assertFalse(DrivePresenceWorker.enqueueIfDue(context))
    }
}
