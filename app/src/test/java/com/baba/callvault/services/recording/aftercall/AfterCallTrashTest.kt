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
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.AfterCallMode
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.trash.DeleteDefault
import com.baba.callvault.data.trash.RouteFakeSettings
import com.baba.callvault.data.trash.RouteFakeTrash
import com.baba.callvault.data.trash.TrashDeleteRouter
import com.baba.callvault.data.trash.TrashOutcome
import com.baba.callvault.data.transcripts.CascadeReason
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
 * #539 part B, U8 and U9 through the real after-call delete ([AfterCallDecision.deleteNow]) and the real router, with part A's trash
 * as a fake: the timeout trashes exactly the copies it may take (never by name), hides the call only when no live copy stays, and an
 * explicit Delete trashes with no second question. A held call trashed from the library has its question withdrawn.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallTrashTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261210_101500_in_0501234567.ogg"
    private val uri = "content://test/tree/doc/document/$name".toUri()
    private val driveUri = "content://drive/doc/a1".toUri()
    private val prefs = AppPreferences(context)

    private val trash = RouteFakeTrash()
    private var settings = RouteFakeSettings()
    private val copyCalls = mutableListOf<List<Uri>>()
    private val byNameCalls = mutableListOf<String>()
    private var realCopyDeleter = AfterCallDecision.copyDeleter
    private var realVerdict = AfterCallDecision.timeoutVerdict
    private var realExists = AfterCallDecision.fileStillExists

    @Before
    fun setUp() = runBlocking {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        prefs.setAfterCallMode(AfterCallMode.ASK)
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        RecordingCatalog.recordLocal(context, name, uri, 1_000L, 1L, origin = RecordingOrigin.RECORDED)
        AfterCallDecision.copyDeleter = { _, uris, _, _ -> copyCalls += uris; RecordingDeleter.DeleteOutcome(true, emptyList()) }
        AfterCallDecision.fileStillExists = { _, _ -> false }
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams(
            settings = { settings },
            trash = { trash },
            deleteByName = { _, item, _ -> byNameCalls += item.displayName; true },
            cancelCopy = { _, _ -> false },
            withdrawHeld = { c, n -> AfterCallDecision.withdrawTrashed(c, n) },
        )
    }

    @After
    fun tearDown() {
        AfterCallDecision.copyDeleter = realCopyDeleter
        AfterCallDecision.timeoutVerdict = realVerdict
        AfterCallDecision.fileStillExists = realExists
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams.APP
        prefs.setAfterCallMode(AfterCallMode.KEEP)
    }

    private fun hold() = AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)!!

    // ---- U9

    @Test
    fun `a timeout with a proven own Drive upload trashes the phone copy and exactly that Drive document, hiding the call`() = runBlocking {
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }

        assertTrue(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true))

        assertEquals(listOf(RouteFakeTrash.CopiesCall(name, listOf(uri, driveUri), hidesName = true)), trash.copiesCalls)
        assertTrue("never deleted, never by name", copyCalls.isEmpty() && trash.trashCalls.isEmpty())
        assertNull("the wait is over", AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `a timeout that may not take the catalogued Drive copy trashes only the phone copy and does not hide the call`() = runBlocking {
        RecordingCatalog.markDrive(context, name, driveUri, 1_000L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Keep(AfterCallTimeoutDrive.KeepReason.CHANGED) }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals(listOf(RouteFakeTrash.CopiesCall(name, listOf(uri), hidesName = false)), trash.copiesCalls)
    }

    @Test
    fun `a timeout with no Drive copy anywhere hides the call`() = runBlocking {
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Keep(AfterCallTimeoutDrive.KeepReason.NO_UPLOAD_ID) }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals(listOf(RouteFakeTrash.CopiesCall(name, listOf(uri), hidesName = true)), trash.copiesCalls)
    }

    @Test
    fun `with the trash off the timeout deletes as before and never reaches the trash`() = runBlocking {
        settings = RouteFakeSettings.OFF
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Keep(AfterCallTimeoutDrive.KeepReason.CHANGED) }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals(listOf(listOf(uri)), copyCalls)
        assertTrue(trash.copiesCalls.isEmpty())
    }

    @Test
    fun `a timeout trash that did not happen keeps the call held while its file is there`() = runBlocking {
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Keep(AfterCallTimeoutDrive.KeepReason.UNREADABLE) }
        AfterCallDecision.fileStillExists = { _, _ -> true }
        trash.answer = { TrashOutcome(emptyList(), emptyList(), emptyList(), failed = true) }

        assertFalse(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true))

        assertNotNull("still waiting, so the check tries again", AfterCallDecisions.peek(context, name))
    }

    // ---- U8

    @Test
    fun `an explicit Delete under Ask each time goes to the trash by name, with no second question`() = runBlocking {
        hold()
        AfterCallDecisions.setDeleteRequested(context, name, requested = true)

        assertTrue(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = false))

        assertEquals(listOf(listOf(name)), trash.trashCalls)
        assertTrue(byNameCalls.isEmpty())
        assertNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `an explicit Delete under Always delete permanently is today's delete`() = runBlocking {
        settings = RouteFakeSettings(default = DeleteDefault.PERMANENT)
        hold()
        AfterCallDecisions.setDeleteRequested(context, name, requested = true)

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = false)

        assertEquals(listOf(name), byNameCalls)
        assertTrue(trash.trashCalls.isEmpty())
    }

    // ---- a held call trashed from the library

    @Test
    fun `a held call moved to the trash from the library has its question withdrawn`() {
        hold()

        assertEquals(1, AfterCallDecision.withdrawTrashed(context, listOf(name)))

        assertNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `a held call whose Delete was tapped is left to its own flow`() {
        hold()
        AfterCallDecisions.setDeleteRequested(context, name, requested = true)

        assertEquals(0, AfterCallDecision.withdrawTrashed(context, listOf(name)))

        assertNotNull(AfterCallDecisions.peek(context, name))
    }
}
