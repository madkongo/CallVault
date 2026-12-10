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
    private var realSnapshot = AfterCallDecision.trashSnapshot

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
            recordingKeys = { _, n -> trash.keysOf(n) },
        )
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        org.robolectric.shadows.ShadowToast.reset()
    }

    @After
    fun tearDown() {
        AfterCallDecision.copyDeleter = realCopyDeleter
        AfterCallDecision.timeoutVerdict = realVerdict
        AfterCallDecision.fileStillExists = realExists
        AfterCallDecision.trashSnapshot = realSnapshot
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

    // ---- U8: "Moved to trash · Undo" (round 2)

    private fun posted(held: AfterCallDecisions.Held) =
        shadowOf(context.getSystemService(android.app.NotificationManager::class.java)).getNotification(held.notificationId)

    private fun titleOf(n: android.app.Notification?) = n?.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()

    @Test
    fun `a Delete tap that goes to the trash says Moved to trash, and one that deletes says deleted`() {
        val held = hold()
        AfterCallDecision.delete(context, name)
        assertEquals(context.getString(com.baba.callvault.R.string.trashb_aftercall_moved_to_trash_title), titleOf(posted(held)))

        AfterCallDecision.undo(context, name, repost = false)
        settings = RouteFakeSettings(default = DeleteDefault.PERMANENT)
        AfterCallDecision.delete(context, name)
        assertEquals(context.getString(com.baba.callvault.R.string.after_call_deleted_title), titleOf(posted(held)))
    }

    @Test
    fun `after the act the notice stays Moved to trash, and its Undo carries exactly the entry this Delete created`() = runBlocking {
        val older = com.baba.callvault.data.trash.TrashKey(name, com.baba.callvault.data.transcripts.db.TrashKind.RECORDING, 5L)
        trash.keys += older // an earlier recording of the same name, trashed before
        val held = hold()
        AfterCallDecisions.setDeleteRequested(context, name, requested = true)

        assertTrue(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = false))

        val n = posted(held)
        assertEquals(context.getString(com.baba.callvault.R.string.trashb_aftercall_moved_to_trash_title), titleOf(n))
        val intent = shadowOf(n!!.actions.single().actionIntent).savedIntent
        assertEquals(AfterCallDecisionReceiver.ACTION_UNDO_TRASH, intent.action)
        assertEquals(trash.keysOf(name) - older, AfterCallDecisionReceiver.trashKeysOf(intent, name))
    }

    @Test
    fun `the trash Undo restores exactly its keys and clears the notice`() = runBlocking {
        val key = com.baba.callvault.data.trash.TrashKey(name, com.baba.callvault.data.transcripts.db.TrashKind.RECORDING, 42L)

        AfterCallDecision.undoTrashAndTell(context, name, listOf(key), notificationId = 7)

        assertEquals(listOf(listOf(key)), trash.restoreCalls)
        assertNull(org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a trash Undo that cannot restore tells the user, and one with no keys restores nothing and tells too`() = runBlocking {
        trash.restoreAnswer = { com.baba.callvault.data.trash.RestoreResult.NameTaken }
        val key = com.baba.callvault.data.trash.TrashKey(name, com.baba.callvault.data.transcripts.db.TrashKind.RECORDING, 42L)

        AfterCallDecision.undoTrashAndTell(context, name, listOf(key), notificationId = 7)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(context.getString(com.baba.callvault.R.string.trashb_undo_failed), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())

        org.robolectric.shadows.ShadowToast.reset()
        AfterCallDecision.undoTrashAndTell(context, name, emptyList(), notificationId = 7)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, trash.restoreCalls.size)
        assertEquals(context.getString(com.baba.callvault.R.string.trashb_undo_failed), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    // ---- review H3 and M2

    @Test
    fun `a Delete or the timeout of a call already in the trash does nothing to it and just ends the wait (H3)`() = runBlocking {
        for (timeout in listOf(false, true)) {
            hold().let { if (!timeout) AfterCallDecisions.setDeleteRequested(context, name, true) }
            AfterCallDecision.trashSnapshot = { com.baba.callvault.data.trash.TrashedKeys.Snapshot(setOf(name), emptySet()) }
            AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }

            assertFalse(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = timeout))

            assertTrue("a trashed call was acted on", trash.trashCalls.isEmpty() && trash.copiesCalls.isEmpty() && byNameCalls.isEmpty() && copyCalls.isEmpty())
            assertNull("the wait is over", AfterCallDecisions.peek(context, name))
        }
    }

    @Test
    fun `a trash that cannot be read leaves the held call untouched and waiting (H3, unknown means keep)`() = runBlocking {
        hold()
        AfterCallDecision.trashSnapshot = { null }
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }

        assertFalse(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true))

        assertTrue(trash.trashCalls.isEmpty() && trash.copiesCalls.isEmpty() && byNameCalls.isEmpty() && copyCalls.isEmpty())
        assertTrue("still held", AfterCallDecisions.peek(context, name) != null)
    }

    @Test
    fun `a timeout that takes its own Drive upload but leaves another catalogued Drive copy does not hide the call (M2)`() = runBlocking {
        RecordingCatalog.markDrive(context, name, "content://drive/doc/other".toUri(), 1_000L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals(listOf(RouteFakeTrash.CopiesCall(name, listOf(uri, driveUri), hidesName = false)), trash.copiesCalls)
    }
}
