/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.aftercall

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.TwoFoldersProvider
import com.baba.callvault.data.recordings.db.PendingUserDeleteEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-083 (G11-A, H1): deleting a held recording in the app withdraws its keep-or-delete question, on the deleter's own
 * DELETED + completed outcome in the process, or at start-up on our recorded intent plus our own bookkeeping. No provider
 * read decides "gone". Real deleter, real catalog, a real content provider for the two folders.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallWithdrawTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val authority = "two.folders"
    private val name = "20261127_101010.000+0200_in_0501111111.ogg"
    private fun uri(root: String) = "content://$authority/tree/$root/document/$root%2F$name".toUri()
    private val originalWithdrawer = RecordingDeleter.withdrawer
    private val originalPresence = AfterCallDecision.catalogPresence
    private val originalExists = AfterCallDecision.fileStillExists

    @Before
    fun setUp(): Unit = runBlocking {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri("content://$authority/tree/drive".toUri())
            setAfterCallMode(AppPreferences.AfterCallMode.ASK)
        }
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        TwoFoldersProvider.files += listOf("dev/$name", "drive/$name")
        dao.upsert(RecordingEntry(name, localUri = uri("dev").toString(), driveUri = uri("drive").toString(), localSizeBytes = 100L, driveSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        assertNotNull(AfterCallDecisions.hold(context, name, uri("dev"), "audio/ogg", isVoip = false))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        RecordingDeleter.withdrawer = originalWithdrawer
        AfterCallDecision.catalogPresence = originalPresence
        AfterCallDecision.fileStillExists = originalExists
        TranscriptCascade.deleteFor(context, listOf(name), CascadeReason.USER_DELETE)
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        RecordingDatabase.get(context).pendingUserDeleteDao().clear(listOf(name))
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
    }

    private fun item() = RecordingItem(
        uri = uri("dev"), displayName = name, sizeBytes = 100L, lastModified = 1_000L, direction = null,
        displayDate = null, startedAtMillis = null, number = null,
    )

    private fun deleteInApp() = runBlocking { RecordingDeleter.deleteRecordings(context, listOf(item())) }

    @Test
    fun `DELETED and completed - the question is withdrawn`() {
        deleteInApp()
        assertNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `exists() reading false while the catalog row stays - the question is kept`() {
        AfterCallDecision.fileStillExists = { _, _ -> false } // the r1 design's trap: any provider error reads as "gone"
        TwoFoldersProvider.refuse += "dev/$name"
        deleteInApp()
        assertNotNull("the device copy survived, so the question stays", AfterCallDecisions.peek(context, name))
        reconcile()
        assertNotNull("the catalog row is present, so start-up keeps it too", AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `ABSENT without DELETED for the held copy - nothing in the process`() {
        TwoFoldersProvider.files.remove("dev/$name") // the held copy is already gone: ABSENT, not DELETED
        deleteInApp()
        assertNotNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `Delete tapped on the question - the after-call flow owns it, nothing withdrawn`() {
        AfterCallDecisions.setDeleteRequested(context, name, requested = true)
        deleteInApp()
        assertNotNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `the withdraw runs after the deleter's lock is released`() {
        var busyAtWithdraw: Boolean? = null
        RecordingDeleter.withdrawer = { _, _, _ -> busyAtWithdraw = RecordingDeleter.isBusy }
        deleteInApp()
        assertEquals(false, busyAtWithdraw)
    }

    @Test
    fun `a reported survivor clears the intent mark`() {
        TwoFoldersProvider.refuse += "drive/$name"
        deleteInApp()
        val held = AfterCallDecisions.peek(context, name)
        assertNotNull(held)
        assertFalse(held!!.userDeleteStarted)
    }

    // ---- the start-up reconcile ----

    private fun reconcile() {
        AfterCallDecision.lastWithdrawCheck = null
        AfterCallDecision.reconcile(context)
        runBlocking { AfterCallDecision.lastWithdrawCheck?.join() }
    }

    private fun heldWithIntent(): AfterCallDecisions.Held =
        AfterCallDecisions.setUserDeleteStarted(context, name, started = true)!!

    @Test
    fun `reconcile - intent, catalog absent, no pending row - withdrawn`() = runBlocking {
        heldWithIntent()
        dao.deleteByName(name)
        reconcile()
        assertNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `reconcile - intent, catalog present - kept`() {
        heldWithIntent()
        reconcile()
        assertNotNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `reconcile - intent, a pending delete row - kept for the drain`() = runBlocking {
        heldWithIntent()
        dao.deleteByName(name)
        RecordingDatabase.get(context).pendingUserDeleteDao().insertAll(listOf(PendingUserDeleteEntry(name, 1L, "")))
        reconcile()
        assertNotNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `reconcile - a read that fails - kept`() = runBlocking {
        heldWithIntent()
        dao.deleteByName(name)
        AfterCallDecision.catalogPresence = { _, _ -> null }
        reconcile()
        assertNotNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `reconcile - no intent, catalog absent - never read as a user delete`() = runBlocking {
        dao.deleteByName(name)
        reconcile()
        assertNotNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `reconcile - intent but Delete tapped on the question - kept`() = runBlocking {
        heldWithIntent()
        AfterCallDecisions.setDeleteRequested(context, name, requested = true)
        dao.deleteByName(name)
        reconcile()
        assertTrue(AfterCallDecisions.peek(context, name)?.deleteRequested == true)
    }
}
