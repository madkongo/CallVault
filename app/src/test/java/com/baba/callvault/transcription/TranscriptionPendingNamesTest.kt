/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.system.storage.AfterCallPendingSeam
import com.baba.callvault.system.storage.MoveSkips
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.testing.SourceBlock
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
 * The real [com.baba.callvault.system.storage.AfterCallPending] (G16-C seam, G10-F binding; brief correction 2): a Drive-only move
 * (T4) keeps the device copy of every recording that a queued, running or parked TRANSCRIPTION of any kind still needs. Built
 * through the real scheduler, parking and rename forwarding; unknown (WorkManager unread, untagged 2.5.1 work) is null.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptionPendingNamesTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val month = 30L * 24 * 60 * 60_000L
    private val rows = NAMES.map { RecordingEntry(it, lastModified = now - month, origin = RecordingOrigin.RECORDED) }

    @Before
    fun setUp() {
        QueueTestKit.reset(context, rows = NAMES)
        QueueTestKit.startWorkManager(workManagerRule, QueueTestKit.Script())
        AfterCallPendingSeam.binding = AfterCallPendingSeam.DEFAULT
        com.baba.callvault.data.transcripts.TextDeleteTestKit.clearTables(context)
        TranscriptionPendingNames.resetForTest()
        // The engine is ready unless a test says otherwise (G-M1: only work that can progress keeps a copy).
        installModel()
    }

    @After
    fun tearDown() {
        AfterCallPendingSeam.binding = AfterCallPendingSeam.DEFAULT
        QueueTestKit.reset(context, rows = NAMES)
        com.baba.callvault.data.transcripts.TextDeleteTestKit.clearTables(context)
        TranscriptionPendingNames.resetForTest()
        TranscriptionCanRun.onUnmeteredNow = { com.baba.callvault.transcription.model.DownloadNetworkChoice.onUnmeteredNow(it) }
        com.baba.callvault.transcription.model.ModelDownloadFailures.clear(context, modelId())
        AppPreferences(context).setTranscriptionService(com.baba.callvault.transcription.cloud.TranscriptionService.ON_DEVICE)
        modelFile().delete()
    }

    private fun modelId(): String = (com.baba.callvault.transcription.model.TranscriptionModel.fromId(AppPreferences(context).getTranscriptionModelId())
        ?: com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT).id

    private fun modelFile(): java.io.File {
        val model = com.baba.callvault.transcription.model.TranscriptionModel.fromId(AppPreferences(context).getTranscriptionModelId())
            ?: com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT
        return java.io.File(com.baba.callvault.transcription.model.ModelRepository.modelsDir(context), model.fileName)
    }

    /** A sparse file of the model's exact size: what `ModelRepository.isInstalled` checks. */
    private fun installModel() {
        val model = com.baba.callvault.transcription.model.TranscriptionModel.fromId(AppPreferences(context).getTranscriptionModelId())
            ?: com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT
        java.io.RandomAccessFile(modelFile(), "rw").use { it.setLength(model.sizeBytes) }
    }

    private fun timeline() = QueueTestKit.timeline(context)

    private fun names() = runBlocking { TranscriptionPendingNames.names(context, rows, now) }

    @Test
    fun `nothing pending is an empty set, never unknown`() {
        assertEquals(emptySet<String>(), names())
    }

    @Test
    fun `a queued after-call run keeps its recording`() {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, A)
        assertEquals(setOf(A), names())
    }

    @Test
    fun `a queued tap keeps its recording`() {
        TranscriptionScheduler.runNow(context, B)
        assertEquals(setOf(B), names())
    }

    @Test
    fun `a finished run keeps nothing`() {
        TranscriptionScheduler.runNow(context, B)
        WorkManager.getInstance(context).cancelUniqueWork(TranscriptionControl.TAP_WORK_PREFIX + B).result.get()
        assertEquals(emptySet<String>(), names())
    }

    @Test
    fun `the nightly sweep keeps every recording it may still transcribe`() = runBlocking {
        val dao = TranscriptDatabase.get(context).transcriptDao()
        dao.upsertTranscript(TranscriptEntry(displayName = A, state = TranscriptState.DONE))
        dao.upsertTranscript(TranscriptEntry(displayName = B, state = TranscriptState.FAILED))
        dao.upsertTranscript(TranscriptEntry(displayName = C, state = TranscriptState.QUEUED))
        TranscriptDatabase.get(context).textDeleteDao().markUserDeleted(D, now)
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        TranscriptionScheduler.apply(context)

        assertEquals("transcribed, failed (never retried) and user-deleted are not the sweep's", setOf(C, E), names())
    }

    @Test
    fun `a parked run keeps its recording, and a parked queue drain keeps the sweep's recordings`() {
        TranscriptionParking.park(context, TranscriptionParking.Parked(A, null, userRequested = false, service = null, afterCall = true))
        assertEquals(setOf(A), names())
        TranscriptionParking.park(context, TranscriptionParking.Parked(null, null, userRequested = false, service = null, afterCall = false))
        assertEquals(NAMES.toSet(), names())
    }

    @Test
    fun `a run queued before a rename keeps the renamed recording`() {
        TranscriptionScheduler.runNow(context, OLD)
        RenameForwarding.commit(context, OLD, B)
        assertTrue("the renamed recording is not kept: ${names()}", B in names().orEmpty())
    }

    @Test
    fun `WorkManager unread is unknown`() {
        TranscriptionWorkList.unreadForTest = true
        assertNull(names())
    }

    private fun seedLegacyAfterCall(name: String) {
        val legacy = OneTimeWorkRequestBuilder<TranscriptionWorker>()
            .setInputData(workDataOf(TranscriptionWorker.KEY_DISPLAY_NAME to name))
            .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
            .addTag(TranscriptionScheduler.TAG_RUN)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + name, ExistingWorkPolicy.KEEP, legacy).result.get()
    }

    @Test
    fun `untagged 2_5_1 work is read like a sweep - untranscribed rows kept, settled ones free, never unknown`() = runBlocking {
        TranscriptDatabase.get(context).transcriptDao().upsertTranscript(TranscriptEntry(displayName = A, state = TranscriptState.DONE))
        seedLegacyAfterCall(B)

        assertEquals(setOf(B, C, D, E), names())
    }

    @Test
    fun `a stuck legacy run with the speech model missing does not block moves`() {
        seedLegacyAfterCall(B)
        modelFile().delete()

        assertEquals(emptySet<String>(), names())
    }

    // ---- G-M1: only work that can progress keeps a device copy ----

    @Test
    fun `the nightly sweep with the speech model missing keeps nothing, and says why once`() {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        TranscriptionScheduler.apply(context)
        modelFile().delete()

        assertEquals(emptySet<String>(), names())
        assertEquals(emptySet<String>(), names())

        val line = "transcription cannot run (speech model missing)"
        assertEquals("the cause is told once per change, not per run: ${timeline()}", 1, Regex(Regex.escape(line)).findAll(timeline()).count())
        assertFalse("a name in the line", timeline().contains("in_a"))
    }

    @Test
    fun `the nightly sweep with the model present keeps its recordings`() {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        TranscriptionScheduler.apply(context)

        assertEquals(NAMES.toSet(), names())
    }

    @Test
    fun `a cloud service that is not set up keeps nothing for the sweep`() {
        AppPreferences(context).setTranscriptionService(com.baba.callvault.transcription.cloud.TranscriptionService.GROQ)
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        TranscriptionScheduler.apply(context)

        assertEquals(emptySet<String>(), names())
        assertTrue(timeline().contains("transcription cannot run (cloud service not set up)"))
    }

    @Test
    fun `a named run waiting for a missing model keeps nothing`() {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, A)
        modelFile().delete()

        assertEquals(emptySet<String>(), names())
    }

    // ---- r3: the "can run again" line, and a download in progress ----

    @Test
    fun `can run again is told only when held work is ready again, never when the work just went away`() {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        modelFile().delete()
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, A)
        assertEquals(emptySet<String>(), names())
        WorkManager.getInstance(context).cancelUniqueWork(TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + A).result.get()
        names()
        assertFalse("told 'can run again' while the model is still missing: ${timeline()}", timeline().contains("transcription can run again"))

        installModel()
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, B)
        assertEquals(setOf(B), names())
        assertEquals(1, Regex("transcription can run again").findAll(timeline()).count())
    }

    @Test
    fun `a speech model download in progress keeps the hold, so calls do not move during it`() {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        TranscriptionScheduler.apply(context)
        modelFile().delete()
        val model = com.baba.callvault.transcription.model.TranscriptionModel.fromId(AppPreferences(context).getTranscriptionModelId())
            ?: com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT
        TranscriptionCanRun.onUnmeteredNow = { true }
        com.baba.callvault.transcription.model.ModelDownloadWorker.enqueue(context, model)

        assertEquals(NAMES.toSet(), names())
        assertFalse(timeline().contains("transcription cannot run"))
        assertFalse("an arriving model is not 'can run'", timeline().contains("transcription can run again"))
    }

    private fun stalledSweep(): com.baba.callvault.transcription.model.TranscriptionModel {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        TranscriptionScheduler.apply(context)
        modelFile().delete()
        val model = com.baba.callvault.transcription.model.TranscriptionModel.fromId(AppPreferences(context).getTranscriptionModelId())
            ?: com.baba.callvault.transcription.model.TranscriptionModel.DEFAULT
        com.baba.callvault.transcription.model.ModelDownloadWorker.enqueue(context, model)
        return model
    }

    @Test
    fun `a download retrying after a failure releases the hold and says why, never can run again (r4 R3-M1)`() {
        val model = stalledSweep()
        TranscriptionCanRun.onUnmeteredNow = { true }
        com.baba.callvault.transcription.model.ModelDownloadFailures.record(context, model.id, com.baba.callvault.transcription.model.ModelDownloadFailures.Kind.SERVER)

        assertEquals(emptySet<String>(), names())
        assertTrue(timeline().contains("transcription cannot run (speech model download retrying after a failure)"))
        assertFalse(timeline().contains("transcription can run again"))
    }

    @Test
    fun `a Wi-Fi-only download while the phone is off Wi-Fi releases the hold and says why (r4 R3-M1)`() {
        stalledSweep()
        TranscriptionCanRun.onUnmeteredNow = { false }

        assertEquals(emptySet<String>(), names())
        assertTrue(timeline().contains("transcription cannot run (speech model download waiting for Wi-Fi)"))
    }

    @Test
    fun `an engine check that throws keeps the copy and never says can run again (r4 L)`() {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        TranscriptionScheduler.apply(context)
        modelFile().delete()
        assertEquals(emptySet<String>(), names())
        assertTrue(timeline().contains("transcription cannot run (speech model missing)"))
        stalledSweep()
        TranscriptionCanRun.onUnmeteredNow = { throw IllegalStateException("connectivity service died") }

        assertEquals("unknown keeps the sweep's calls", NAMES.toSet(), names())
        assertFalse(timeline().contains("transcription can run again"))
    }

    @Test
    fun `with TinyASR, a run keeps its copy by its own language's file, not by the setting's`() {
        val prefs = AppPreferences(context)
        val hebrew = com.baba.callvault.transcription.model.TranscriptionModel.TINYASR_HE
        val file = java.io.File(com.baba.callvault.transcription.model.ModelRepository.modelsDir(context), hebrew.fileName)
        modelFile().delete()
        prefs.setTranscriptionLanguage("en")
        prefs.setTranscriptionModelId(com.baba.callvault.transcription.model.TranscriptionModel.TINYASR_EN_RU_UK.id)
        try {
            java.io.RandomAccessFile(file, "rw").use { it.setLength(hebrew.sizeBytes) }
            runBlocking {
                TranscriptionParking.park(context, TranscriptionParking.Parked(A, "fr", true, null, afterCall = false))
                TranscriptionParking.park(context, TranscriptionParking.Parked(B, "he", true, null, afterCall = false))
            }
            assertEquals(setOf(B), names())
        } finally {
            file.delete()
        }
    }

    // ---- G-M3: the race window ----

    @Test
    fun `a held run released while the work list is read is still counted`() {
        val held = TranscriptionParking.Parked(A, null, userRequested = true, service = null, afterCall = false)
        TranscriptionParking.park(context, held)
        // Between the work-list read and the second parking read, the release enqueues the run and clears the record
        // (TranscriptionHolds' order): the first read missed the work, the second misses the record.
        TranscriptionPendingNames.afterWorkReadForTest = { TranscriptionParking.clear(context, held.key) }

        assertEquals(setOf(A), names())
    }

    @Test
    fun `the one-name re-check before a delete sees a tap made after the list was read`() = runBlocking {
        assertEquals(emptySet<String>(), names())
        TranscriptionScheduler.runNow(context, A)

        assertTrue("a tap made after the load is not seen before the delete", TranscriptionPendingNames.pendingNow(context, A, now))
        assertFalse(TranscriptionPendingNames.pendingNow(context, B, now))
        TranscriptionWorkList.unreadForTest = true
        assertTrue("unknown must keep the copy", TranscriptionPendingNames.pendingNow(context, B, now))
    }

    @Test
    fun `summaries do not keep the audio`() {
        val summary = OneTimeWorkRequestBuilder<TranscriptionWorker>()
            .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
            .addTag(com.baba.callvault.summary.SummaryScheduler.TAG_ALL)
            .addTag(com.baba.callvault.summary.SummaryScheduler.tagFor(A))
            .build()
        WorkManager.getInstance(context).enqueue(summary).result.get()
        assertEquals(emptySet<String>(), names())
    }

    @Test
    fun `T4's skip list reads the binding - a queued tap's month-old recording keeps its device copy`() = runBlocking {
        TranscriptionScheduler.runNow(context, B)
        AfterCallPendingSeam.binding = TranscriptionPendingNames

        val skips = MoveSkips.load(context, rows, now)

        assertTrue("the queued tap's recording would be moved off the phone", skips.skips(B))
        assertFalse("a month-old recording with nothing queued is still held", skips.skips(A))
    }

    @Test
    fun `the app installs the binding at start`() {
        val onCreate = SourceBlock.after("CallVaultApplication.kt", Regex("""override fun onCreate\(\)"""))
        assertTrue(
            "CallVaultApplication.onCreate does not bind the real pending names",
            Regex("""AfterCallPendingSeam\.binding\s*=\s*[\w.]*TranscriptionPendingNames""").containsMatchIn(onCreate),
        )
    }

    private companion object {
        const val A = "20261020_101500_in_a.ogg"
        const val B = "20261020_111500_in_b.ogg"
        const val C = "20261020_121500_in_c.ogg"
        const val D = "20261020_131500_in_d.ogg"
        const val E = "20261020_141500_in_e.ogg"
        const val OLD = "20261020_111500_in_old.ogg"
        val NAMES = listOf(A, B, C, D, E)
    }
}
