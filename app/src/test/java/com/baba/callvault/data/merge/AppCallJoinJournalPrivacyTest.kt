/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.TranscriptionParking
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-B, the G14 carry (BabApps #442): the app-call join wrote recording NAMES (cut to 60 characters, so past the
 * redactor's file-name rule) and exception messages into the always-on Drive journal. Each line now holds the
 * recordings' stamps and the failure's class only. Through the real [AppCallJoinSuggestion.run], [AppCallJoin.join]
 * and [AppCallJoinSuggestionWorker].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppCallJoinJournalPrivacyTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    // Longer than 60 characters, so a name cut to 60 loses its extension and the redactor's file-name rule cannot see it.
    private val partA = "20261106_100000.000+0200_voip-WhatsApp_Dana Shapiro from the office upstairs.ogg"
    private val phone = "20261106_101000.000+0200_in_0501234567.ogg"
    private val partB = "20261106_101505.000+0200_voip-WhatsApp_Dana Shapiro from the office upstairs.ogg"
    private val dayStart = 1_793_952_000_000L // 2026-11-06 08:00:00 UTC
    private val private = listOf("Dana", "Shapiro", "upstairs", "0501234567")

    @Before
    fun setUp() = runBlocking {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        TranscriptionParking.all(context).forEach { TranscriptionParking.clear(context, it.key) }
        context.getSharedPreferences("cv_app_call_join_suggested", Context.MODE_PRIVATE).edit().clear().commit()
        AppPreferences(context).setStorageTarget(StorageTarget.LOCAL)
        File(context.filesDir, "drive_copy_journal.txt").delete()
        AppCallJoinSuggestion.poster = { _, _ -> }
        AppCallJoin.merger = { _, first, _ -> MergeService.Outcome.Merged(first, 2) }
        AppCallJoinSuggestion.nowMs = { dayStart + 30 * 60_000L }
        AppCallJoinSuggestion.isBusy = { false }
    }

    @After
    fun tearDown() {
        AppCallJoinSuggestion.poster = { _, _ -> }
        AppCallJoin.merger = { c, a, b -> MergeService.merge(c, a, listOf(b)) }
        AppCallJoinSuggestion.nowMs = { System.currentTimeMillis() }
        AppCallJoinSuggestion.isBusy = { false }
        File(context.filesDir, "drive_copy_journal.txt").delete()
    }

    private suspend fun seed() {
        for ((name, seconds) in listOf(partA to 600L, phone to 300L, partB to 600L)) {
            RecordingCatalog.recordLocal(context, name, "content://dev/$name".toUri(), 1_000L, 1L, origin = RecordingOrigin.RECORDED)
            RecordingCatalog.setDuration(context, name, seconds)
        }
    }

    private fun journal(): String = DriveCopyJournal.readForReport(context).orEmpty()

    private fun assertPrivate(text: String) = private.forEach { assertFalse("the journal kept '$it': $text", text.contains(it)) }

    @Test
    fun theOfferLineNamesTheStampsOnly() = runBlocking {
        seed()
        AppCallJoinSuggestion.run(context)
        val text = journal()
        assertTrue(text, text.contains("offering to join the two parts of one call: stamp=20261106100000000.ogg dir=voip-WhatsApp + stamp=20261106101505000.ogg dir=voip-WhatsApp"))
        assertPrivate(text)
    }

    @Test
    fun aFailedPostLogsTheClassOnly() = runBlocking {
        seed()
        AppCallJoinSuggestion.poster = { _, s -> throw IllegalStateException("no channel for ${s.contact} Shapiro") }
        AppCallJoinSuggestion.run(context)
        val text = journal()
        assertTrue(text, text.contains("the offer could not be posted: IllegalStateException"))
        assertPrivate(text)
    }

    @Test
    fun theTapLineNamesTheStampsOnly() = runBlocking {
        seed()
        AppCallJoin.join(context, partA, partB)
        val text = journal()
        assertTrue(text, text.contains("app-call join: the user tapped Join for stamp=20261106100000000.ogg dir=voip-WhatsApp + stamp=20261106101505000.ogg dir=voip-WhatsApp"))
        assertPrivate(text)
    }

    @Test
    fun aFailedCheckInTheWorkerLogsTheClassOnly() = runBlocking {
        AppCallJoinSuggestion.nowMs = { throw IllegalStateException("while reading Dana Shapiro's call") }
        val result = TestListenableWorkerBuilder<AppCallJoinSuggestionWorker>(context).build().doWork()
        assertTrue(result is ListenableWorker.Result.Success)
        val text = journal()
        assertTrue(text, text.contains("app-call join: the check failed: IllegalStateException"))
        assertPrivate(text)
    }
}
