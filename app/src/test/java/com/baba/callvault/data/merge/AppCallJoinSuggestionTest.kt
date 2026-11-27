/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.TranscriptionParking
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

/**
 * Audit #7: the two parts of an app call cut by a phone call are OFFERED for joining, from the catalog alone. Nothing is
 * merged without the user's tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppCallJoinSuggestionTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    // 2026-11-06 10:00:00 +02:00 = 08:00:00 UTC.
    private val partA = "20261106_100000.000+0200_voip-WhatsApp_Dana.ogg"
    private val phone = "20261106_101000.000+0200_in_0501234567.ogg"
    private val partB = "20261106_101505.000+0200_voip-WhatsApp_Dana.ogg"
    private val dayStart = 1_793_952_000_000L // 2026-11-06 08:00:00 UTC

    private val posted = mutableListOf<AppCallJoinSuggestion.Suggestion>()
    private val merges = mutableListOf<Pair<String, String>>()
    private val prefs = AppPreferences(context)

    @Before
    fun setUp() = runBlocking {
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        TranscriptionParking.all(context).forEach { TranscriptionParking.clear(context, it.key) }
        context.getSharedPreferences("cv_app_call_join_suggested", Context.MODE_PRIVATE).edit().clear().commit()
        prefs.setStorageTarget(StorageTarget.LOCAL)
        posted.clear()
        merges.clear()
        AppCallJoinSuggestion.poster = { _, s -> posted += s }
        AppCallJoin.merger = { _, first, then ->
            merges += first to then
            MergeService.Outcome.Merged(first, 2)
        }
        AppCallJoinSuggestion.nowMs = { dayStart + 30 * 60_000L }
        AppCallJoinSuggestion.isBusy = { false }
    }

    @After
    fun tearDown() {
        AppCallJoinSuggestion.poster = { _, _ -> }
        AppCallJoin.merger = { c, a, b -> MergeService.merge(c, a, listOf(b)) }
        AppCallJoinSuggestion.nowMs = { System.currentTimeMillis() }
        AppCallJoinSuggestion.isBusy = { false }
    }

    private suspend fun catalogue(name: String, seconds: Long) {
        RecordingCatalog.recordLocal(context, name, "content://dev/$name".toUri(), 1_000L, 1L, origin = RecordingOrigin.RECORDED)
        RecordingCatalog.setDuration(context, name, seconds)
    }

    private suspend fun seedInterruptedCall() {
        catalogue(partA, 600)   // 10:00 - 10:10
        catalogue(phone, 300)   // 10:10 - 10:15
        catalogue(partB, 600)   // 10:15:05 - 10:25:05
    }

    @Test
    fun `the two parts around a phone call are offered for joining, once, and never merged by themselves`() = runBlocking {
        seedInterruptedCall()

        val first = AppCallJoinSuggestion.run(context)
        val second = AppCallJoinSuggestion.run(context)

        assertEquals(1, first)
        assertEquals(listOf(AppCallJoinSuggestion.Suggestion(partA, partB, "WhatsApp", "Dana")), posted)
        assertEquals("offered once", 0, second)
        assertTrue("no merge without a tap", merges.isEmpty())
    }

    @Test
    fun `no phone call in the gap means no offer`() = runBlocking {
        catalogue(partA, 600)
        catalogue(partB, 600)

        assertEquals(0, AppCallJoinSuggestion.run(context))
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `a part still waiting for its keep-or-delete answer is not offered`() = runBlocking {
        seedInterruptedCall()
        AfterCallDecisions.hold(context, partB, "content://dev/$partB".toUri(), "audio/ogg", isVoip = true)

        assertEquals(0, AppCallJoinSuggestion.run(context))
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `a part with queued or running transcription is not offered`() = runBlocking {
        seedInterruptedCall()
        TranscriptDatabase.get(context).transcriptDao().upsertTranscript(TranscriptEntry(partA, TranscriptState.QUEUED, modelId = "m"))

        assertEquals(0, AppCallJoinSuggestion.run(context))
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `a part with a parked transcription run is not offered`() = runBlocking {
        seedInterruptedCall()
        TranscriptionParking.park(context, TranscriptionParking.Parked(partB, null, userRequested = false, service = null, afterCall = true))

        assertEquals(0, AppCallJoinSuggestion.run(context))
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `in Drive-only mode nothing is offered, since an un-merge could not download the parts`() = runBlocking {
        seedInterruptedCall()
        prefs.setStorageTarget(StorageTarget.DRIVE)

        assertEquals(0, AppCallJoinSuggestion.run(context))
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `a part that is only in Drive is not offered`() = runBlocking {
        catalogue(partA, 600)
        catalogue(phone, 300)
        RecordingCatalog.markDrive(context, partB, "content://drive/b".toUri(), 1_000L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        RecordingCatalog.setDuration(context, partB, 600)

        assertEquals(0, AppCallJoinSuggestion.run(context))
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `while a call is going nothing is offered`() = runBlocking {
        seedInterruptedCall()
        AppCallJoinSuggestion.isBusy = { true }

        assertEquals(0, AppCallJoinSuggestion.run(context))
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `old offers are forgotten so the list stays small`() = runBlocking {
        val store = context.getSharedPreferences("cv_app_call_join_suggested", Context.MODE_PRIVATE)
        store.edit().putLong("old|pair", dayStart - 3 * 24 * 3_600_000L).putLong("new|pair", dayStart).commit()

        AppCallJoinSuggestion.run(context)

        assertTrue(!store.contains("old|pair"))
        assertTrue(store.contains("new|pair"))
    }

    @Test
    fun `recording an app call schedules the check, any other recording does not`() {
        AppCallJoinSuggestion.scheduleIfAppCall(context, phone)
        assertTrue(WorkManager.getInstance(context).getWorkInfosForUniqueWork(AppCallJoinSuggestion.WORK_NAME).get().isEmpty())

        AppCallJoinSuggestion.scheduleIfAppCall(context, partB)

        val states = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AppCallJoinSuggestion.WORK_NAME).get().map { it.state }
        assertEquals(listOf(WorkInfo.State.ENQUEUED), states)
    }

    @Test
    fun `a tap on Join for a part that is gone merges nothing`() = runBlocking {
        catalogue(partA, 600)

        val outcome = AppCallJoin.join(context, partA, partB)

        assertTrue(outcome is MergeService.Outcome.Refused)
        assertTrue(merges.isEmpty())
    }

    @Test
    fun `a tap on Join runs the ordinary merge in the order offered`() = runBlocking {
        seedInterruptedCall()
        val outcome = AppCallJoin.join(context, partA, partB)

        assertEquals(listOf(partA to partB), merges)
        assertTrue(outcome is MergeService.Outcome.Merged)
    }

    @Test
    fun `a tap on Join is refused while a part has queued transcription, like the offer`() = runBlocking {
        seedInterruptedCall()
        TranscriptDatabase.get(context).transcriptDao().upsertTranscript(TranscriptEntry(partA, TranscriptState.QUEUED, modelId = "m"))

        assertTrue(AppCallJoin.join(context, partA, partB) is MergeService.Outcome.Refused)
        assertTrue(merges.isEmpty())
    }

    @Test
    fun `a tap on Join is refused for a part with a parked run, and in Drive-only mode`() = runBlocking {
        seedInterruptedCall()
        TranscriptionParking.park(context, TranscriptionParking.Parked(partB, null, userRequested = false, service = null, afterCall = true))
        assertTrue(AppCallJoin.join(context, partA, partB) is MergeService.Outcome.Refused)

        TranscriptionParking.clear(context, "n:$partB")
        prefs.setStorageTarget(StorageTarget.DRIVE)
        assertTrue(AppCallJoin.join(context, partA, partB) is MergeService.Outcome.Refused)
        assertTrue(merges.isEmpty())
    }
}
