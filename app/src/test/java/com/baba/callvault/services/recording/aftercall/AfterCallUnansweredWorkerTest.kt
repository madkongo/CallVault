/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.aftercall

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.AfterCallUnanswered
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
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

/** The 24-hour check, end to end against the real store, catalog and transcripts database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallUnansweredWorkerTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261106_101500_in_0501234567.ogg"
    private val uri = "content://test/tree/doc/document/$name".toUri()
    private val prefs = AppPreferences(context)

    @Before
    fun setUp() = runBlocking {
        // #539: these pin today's delete; the trash's own routes are AfterCallTrashTest's.
        com.baba.callvault.data.trash.TrashDeleteRouter.seams = com.baba.callvault.data.trash.TrashDeleteRouter.Seams(settings = { com.baba.callvault.data.trash.RouteFakeSettings.OFF })
        // The delete asks the provider directly; one that answers "no such document" means gone (an unknown authority is UNKNOWN, kept).
        com.baba.callvault.data.recordings.TwoFoldersProvider.reset()
        org.robolectric.Robolectric.setupContentProvider(com.baba.callvault.data.recordings.TwoFoldersProvider::class.java, "test")
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        if (TranscriptDatabase.exists(context)) TranscriptDatabase.get(context).favouriteDao().deleteFor(name)
        prefs.setAfterCallUnanswered(AfterCallUnanswered.DELETE_AFTER_24H)
    }

    @After
    fun tearDown() {
        com.baba.callvault.data.trash.TrashDeleteRouter.seams = com.baba.callvault.data.trash.TrashDeleteRouter.Seams.APP
        prefs.setAfterCallUnanswered(AfterCallUnanswered.KEEP)
    }

    @Test
    fun `an untouched recording is deleted under delete after 24 hours once its question had its day`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, uri, 1_000L, 1L, origin = RecordingOrigin.RECORDED)
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false, askedAt = System.currentTimeMillis() - AfterCallPolicy.UNANSWERED_DELAY_MS - 5_000L)
        AfterCallDecisions.markShown(context, name, now = System.currentTimeMillis() - AfterCallPolicy.UNANSWERED_DELAY_MS - 1_000L)

        runCheck()

        assertNull(AfterCallDecisions.peek(context, name))
        assertFalse(catalogued())
    }

    @Test
    fun `a recording whose question was never shown is kept under delete after 24 hours (C104)`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, uri, 1_000L, 1L, origin = RecordingOrigin.RECORDED)
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)

        runCheck()

        assertNull("the wait is over", AfterCallDecisions.peek(context, name))
        assertTrue("and nothing was deleted", catalogued())
    }

    @Test
    fun `a question shown only an hour ago keeps its recording and is checked again later`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, uri, 1_000L, 1L, origin = RecordingOrigin.RECORDED)
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false, askedAt = System.currentTimeMillis() - 2 * 3_600_000L)
        AfterCallDecisions.markShown(context, name, now = System.currentTimeMillis() - 3_600_000L)

        runCheck()

        assertTrue("still waiting for its answer", AfterCallDecisions.peek(context, name) != null)
        assertTrue(catalogued())
        val infos = androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWork("after_call_unanswered_$name").get()
        assertEquals(androidx.work.WorkInfo.State.ENQUEUED, infos.single().state)
    }

    @Test
    fun `a starred recording is kept even under delete after 24 hours`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, uri, 1_000L, 1L, origin = RecordingOrigin.RECORDED)
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)
        TranscriptDatabase.get(context).favouriteDao().add(name)

        runCheck()

        assertNull("kept: the wait is over", AfterCallDecisions.peek(context, name))
        assertTrue("and the recording is still there", catalogued())
    }

    @Test
    fun `a recording a merge took out of the catalog is only released`() = runBlocking {
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)

        runCheck()

        assertNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `an untouched recording is not engaged`() = runBlocking {
        TranscriptDatabase.get(context) // exists, but holds nothing for this name
        assertFalse(AfterCallEngagement.isEngaged(context, "nobody-touched-this.ogg"))
    }

    @Test
    fun `a refused delete makes the delete worker retry, and the unanswered check too`() = runBlocking {
        RecordingCatalog.recordLocal(context, name, uri, 1_000L, 1L, origin = RecordingOrigin.RECORDED)
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)
        AfterCallDecisions.setDeleteRequested(context, name, true)
        val realDeleter = AfterCallDecision.recordingDeleter
        val realExists = AfterCallDecision.fileStillExists
        AfterCallDecision.recordingDeleter = { _, _, _ -> com.baba.callvault.data.trash.TrashDeleteRouter.Explicit(false) }
        AfterCallDecision.fileStillExists = { _, _ -> true }
        try {
            val deleteResult = TestListenableWorkerBuilder<AfterCallDeleteWorker>(context)
                .setInputData(workDataOf(AfterCallWork.KEY_NAME to name)).build().doWork()
            val checkResult = TestListenableWorkerBuilder<AfterCallUnansweredWorker>(context)
                .setInputData(workDataOf(AfterCallWork.KEY_NAME to name)).build().doWork()

            assertEquals(ListenableWorker.Result.retry(), deleteResult)
            assertEquals(ListenableWorker.Result.retry(), checkResult)
            assertTrue(AfterCallDecisions.peek(context, name) != null)
        } finally {
            AfterCallDecision.recordingDeleter = realDeleter
            AfterCallDecision.fileStillExists = realExists
        }
    }

    @Test
    fun `retries stop after the cap so the work cannot loop forever`() {
        assertEquals(ListenableWorker.Result.retry(), AfterCallWork.retryOrGiveUp(true, 0, name))
        assertEquals(ListenableWorker.Result.success(), AfterCallWork.retryOrGiveUp(true, AfterCallWork.MAX_DELETE_ATTEMPTS - 1, name))
        assertEquals(ListenableWorker.Result.success(), AfterCallWork.retryOrGiveUp(false, 0, name))
    }

    private suspend fun runCheck() {
        TestListenableWorkerBuilder<AfterCallUnansweredWorker>(context)
            .setInputData(workDataOf(AfterCallWork.KEY_NAME to name))
            .build()
            .doWork()
    }

    private suspend fun catalogued(): Boolean = RecordingCatalog.contains(context, name) == true
}
