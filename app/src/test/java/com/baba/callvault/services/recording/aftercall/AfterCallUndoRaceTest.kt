/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.aftercall

import android.Manifest
import android.app.Application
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
import com.baba.callvault.data.AppPreferences.AfterCallMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Round 3, gap (a): the notification's Undo racing a delete worker that has already started. Never a delete after a successful Undo:
 * an Undo that lands before the worker is inside the delete lock wins (nothing deleted); one that lands while the files are being
 * deleted is refused (the user is told it is too late), never "undone" and then deleted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallUndoRaceTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261106_101500_in_0501234567.ogg"
    private val uri = "content://test/tree/doc/document/$name".toUri()
    private val prefs = AppPreferences(context)
    private var byNameCalls = 0
    private val realByName = AfterCallDecision.recordingDeleter
    private val realExists = AfterCallDecision.fileStillExists

    @Before
    fun setUp() {
        // #539: these pin today's delete; the trash's own routes are AfterCallTrashTest's.
        com.baba.callvault.data.trash.TrashDeleteRouter.seams = com.baba.callvault.data.trash.TrashDeleteRouter.Seams(settings = { com.baba.callvault.data.trash.RouteFakeSettings.OFF })
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        prefs.setAfterCallMode(AfterCallMode.ASK)
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        byNameCalls = 0
        AfterCallDecision.fileStillExists = { _, _ -> true }
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)!!
        AfterCallDecisions.setDeleteRequested(context, name, requested = true) // Delete tapped; its Undo window has passed
    }

    @After
    fun tearDown() {
        com.baba.callvault.data.trash.TrashDeleteRouter.seams = com.baba.callvault.data.trash.TrashDeleteRouter.Seams.APP
        AfterCallDecision.recordingDeleter = realByName
        AfterCallDecision.fileStillExists = realExists
        prefs.setAfterCallMode(AfterCallMode.KEEP)
    }

    /** Stands in for [com.baba.callvault.data.recordings.RecordingDeleter.deleteRecordings]: the precondition is asked under the lock. */
    private fun deleterThat(beforeLock: () -> Unit = {}, insideDelete: () -> Unit = {}) {
        AfterCallDecision.recordingDeleter = { _, _, stillWanted ->
            beforeLock()
            com.baba.callvault.data.trash.TrashDeleteRouter.Explicit(if (!stillWanted()) false else { insideDelete(); byNameCalls++; true })
        }
    }

    @Test
    fun `order 1, an Undo while the delete worker waits for the lock wins, and nothing is deleted`() = runBlocking {
        var undone: Boolean? = null
        deleterThat(beforeLock = { undone = AfterCallDecision.undo(context, name) })

        val deleted = AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = false)

        assertEquals(true, undone)
        assertFalse(deleted)
        assertEquals("never a delete after a successful Undo", 0, byNameCalls)
        val held = AfterCallDecisions.peek(context, name)
        assertNotNull("still waiting for an answer", held)
        assertFalse(held!!.deleteRequested)
    }

    @Test
    fun `order 2, an Undo while the files are being deleted is refused, and the delete finishes`() = runBlocking {
        var undone: Boolean? = null
        deleterThat(insideDelete = { undone = AfterCallDecision.undo(context, name) })

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = false)

        assertEquals("too late: refused, not undone-then-deleted", false, undone)
        assertEquals(1, byNameCalls)
        assertNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `order 0, an Undo before the worker even starts leaves it nothing to delete, and the worker ends without a retry`() = runBlocking {
        deleterThat()
        assertTrue(AfterCallDecision.undo(context, name))

        val result = TestListenableWorkerBuilder<AfterCallDeleteWorker>(context)
            .setInputData(workDataOf(AfterCallWork.KEY_NAME to name)).build().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(0, byNameCalls)
        assertFalse(AfterCallDecisions.peek(context, name)!!.deleteRequested)
    }

    @Test
    fun `a too-late Undo leaves the scheduled delete work in place, so it still finishes and clears the entry`() {
        assertTrue(AfterCallWork.scheduleDelete(context, name, delayMs = 60_000L, replace = true))
        assertTrue("the worker is inside its lock: files are being deleted", AfterCallDecisions.startExplicitDelete(context, name))

        assertFalse("too late: refused", AfterCallDecision.undo(context, name))

        val infos = androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWork("after_call_delete_$name").get()
        assertTrue(
            "the refused Undo must not cancel the delete (R3-1): a cancelled worker leaves the held entry, and a second Undo would 'restore' a deleted call",
            infos.any { it.state == androidx.work.WorkInfo.State.ENQUEUED },
        )
    }

    @Test
    fun `a delete that could not finish lets Undo work again`() = runBlocking {
        AfterCallDecision.recordingDeleter = { _, _, stillWanted -> stillWanted(); com.baba.callvault.data.trash.TrashDeleteRouter.Explicit(false) } // entered the lock, the provider refused

        assertFalse(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = false))

        assertTrue("nothing is being deleted now, so Undo is honoured", AfterCallDecision.undo(context, name))
    }
}
