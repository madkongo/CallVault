/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import com.baba.callvault.transcription.TranscriptionParking.HoldReason
import com.baba.callvault.transcription.cloud.CloudKeyStore
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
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
 * BabApps #576, round 2: what releases a model hold (the chosen tier, a strict readiness check), that no held call is dropped,
 * that a hold that cannot be written keeps its run, that the one-time notice is marked only when it was shown, and the race between
 * the worker's decision and the hold write. All through the real worker, the real hold store and the real kick.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelHoldRoundTwoTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val model = TranscriptionModel.DEFAULT
    private val other = TranscriptionModel.entries.first { it != TranscriptionModel.DEFAULT && !it.isTinyAsr }
    private val manager get() = shadowOf(context.getSystemService(NotificationManager::class.java))
    private val asked = mutableListOf<TranscriptionKick.Reason>()

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        script.next = { Outcome.SUCCESS }
        QueueTestKit.startWorkManager(workManagerRule, script)
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        TranscriptionWorker.afterCallSimSkip = { _, _, _ -> false }
        TranscriptionScheduler.nothingCanTranscribe = TranscriptionScheduler.realNothingCanTranscribe
        TranscriptionHolds.existingRecordings = { null }
        listOf(model, other).forEach { fileOf(it).delete() }
        // The app wires the engine-settings listener at its start (CallVaultApplication); a unit test starts no application code.
        TranscriptionKick.install(context)
        // Kicks are recorded, not run, unless a test calls kick() itself: a real kick would release holds behind the test's back.
        TranscriptionKick.requester = { _, reason, _ -> asked += reason }
    }

    @After
    fun tearDown() {
        listOf(model, other).forEach { fileOf(it).delete() }
        context.getSharedPreferences(CloudKeyStore.FILE_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        TranscriptionHolds.engineReadyNow = defaultEngineReady
        TranscriptionHolds.existingRecordings = defaultExisting
        TranscriptionHolds.recordHold = defaultRecordHold
        TranscriptionHolds.nowMs = defaultNowMs
        TranscriptionEngineChoice.resetKeyCheckForTest()
        QueueTestKit.reset(context)
    }

    private val defaultEngineReady = TranscriptionHolds.engineReadyNow
    private val defaultExisting = TranscriptionHolds.existingRecordings
    private val defaultRecordHold = TranscriptionHolds.recordHold
    private val defaultNowMs = TranscriptionHolds.nowMs

    private fun fileOf(m: TranscriptionModel) = File(ModelRepository.modelsDir(context), m.fileName)

    private fun install(m: TranscriptionModel) {
        fileOf(m).parentFile?.mkdirs()
        RandomAccessFile(fileOf(m), "rw").use { it.setLength(m.sizeBytes) }
        assertTrue(ModelRepository.isInstalled(context, m))
    }

    private fun worker(name: String, afterCall: Boolean = true, tap: Boolean = false) =
        TestListenableWorkerBuilder<TranscriptionWorker>(context)
            .setInputData(
                workDataOf(
                    TranscriptionWorker.KEY_DISPLAY_NAME to name,
                    TranscriptionWorker.KEY_AFTER_CALL to afterCall,
                    TranscriptionWorker.KEY_USER_REQUESTED to tap,
                ),
            )
            .build()

    private fun held(name: String) = TranscriptionParking.Parked(name, null, false, null, afterCall = true)

    // ---- 1: the chosen tier

    @Test
    fun `choosing a model tier that is already installed asks the held runs again, and they are released`() = runBlocking {
        worker("a.ogg").doWork()
        install(other)

        AppPreferences(context).setTranscriptionModelId(other.id)

        assertTrue("no MODEL_READY after the tier changed: $asked", TranscriptionKick.Reason.MODEL_READY in asked)
        assertEquals(1, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
        assertTrue(TranscriptionParking.all(context).isEmpty())
    }

    @Test
    fun `choosing the tier that is already chosen asks nothing, and choosing one that is not installed releases nothing`() = runBlocking {
        worker("a.ogg").doWork()
        AppPreferences(context).setTranscriptionModelId(other.id)
        asked.clear()
        AppPreferences(context).setTranscriptionModelId(other.id)
        assertTrue("asked for an unchanged tier: $asked", asked.isEmpty())

        assertEquals("a tier that is not installed released a run", 0, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
        assertEquals(1, TranscriptionParking.all(context).size)
    }

    @Test
    fun `with TinyASR, choosing a language whose file is already installed asks the held runs again, and they are released`() = runBlocking {
        val prefs = AppPreferences(context)
        prefs.setTranscriptionLanguage("fr")
        prefs.setTranscriptionModelId(TranscriptionModel.TINYASR_FR_DE.id)
        worker("a.ogg").doWork()
        install(TranscriptionModel.TINYASR_HE)
        assertEquals("another language's file released a run", 0, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
        asked.clear()

        prefs.setTranscriptionLanguage("he")

        assertTrue("no MODEL_READY after the language changed: $asked", TranscriptionKick.Reason.MODEL_READY in asked)
        assertEquals(1, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
    }

    @Test
    fun `with TinyASR, a held run whose own language is ready is released whatever the other held languages lack`() = runBlocking {
        val prefs = AppPreferences(context)
        prefs.setTranscriptionLanguage("en")
        prefs.setTranscriptionModelId(TranscriptionModel.TINYASR_EN_RU_UK.id)
        // On both sides of the runnable one, so neither order lets one language answer for another.
        listOf("a.ogg" to "fr", "b.ogg" to "he", "c.ogg" to "fr").forEach { (name, language) ->
            assertTrue(TranscriptionHolds.holdForMissingModel(context, held(name).copy(language = language), TranscriptionRunGate.Kind.TAP))
        }
        install(TranscriptionModel.TINYASR_HE)

        assertEquals(1, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
        assertEquals(setOf("fr"), TranscriptionParking.all(context).map { it.language }.toSet())
    }

    // ---- 2: the race

    @Test
    fun `a model that arrives between the worker's decision and the hold write releases the run at once`() = runBlocking {
        TranscriptionHolds.engineReadyNow = { _, _ -> true }

        assertEquals(ListenableWorker.Result.success(), worker("a.ogg").doWork())

        assertTrue("the run was left stranded: $asked", TranscriptionKick.Reason.MODEL_READY in asked)
    }

    // ---- 3: strict readiness

    @Test
    fun `choosing a cloud service before its key is typed releases nothing and keeps the notice`() = runBlocking {
        worker("a.ogg").doWork()
        worker("b.ogg").doWork()
        assertNotNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
        AppPreferences(context).setTranscriptionService(TranscriptionService.GROQ)

        assertEquals(0, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))

        assertEquals(2, TranscriptionParking.all(context).size)
        assertNotNull("the notice was taken down although nothing became ready", manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
        // Not posted again either: the user swiped it, and a release that found nothing ready must not bring it back.
        context.getSystemService(NotificationManager::class.java).cancelAll()
        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY)
        assertNull("a release that found nothing ready re-posted the notice", manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
    }

    @Test
    fun `a cloud service with its key but no consent is not ready, and with both it is`() = runBlocking {
        worker("a.ogg").doWork()
        val prefs = AppPreferences(context)
        prefs.setTranscriptionService(TranscriptionService.GROQ)
        context.getSharedPreferences(CloudKeyStore.FILE_NAME, Context.MODE_PRIVATE).edit().putString("key_groq", "sealed").commit()
        // The Keystore is not there in a JVM test; what a real decrypt does is TranscriptionEngineReadyTest's business.
        TranscriptionEngineChoice.keyReadable = { _, _ -> true }

        assertEquals("released without the user's consent", 0, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))

        prefs.recordCloudConsent(TranscriptionService.GROQ)
        assertTrue("the consent was not announced: $asked", TranscriptionKick.Reason.MODEL_READY in asked)
        assertEquals(1, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
        assertNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
    }

    // ---- 4: no run is dropped

    @Test
    fun `no call is dropped however many wait, taps included, and all are released with the model`() = runBlocking {
        val count = 305
        repeat(count) { i ->
            assertTrue(TranscriptionHolds.holdForMissingModel(context, held("c$i.ogg"), TranscriptionRunGate.Kind.AFTER_CALL))
        }
        worker("tap.ogg", afterCall = false, tap = true).doWork()

        assertEquals(count + 1, TranscriptionParking.all(context).size)
        assertFalse(QueueTestKit.timeline(context).contains("NOT held"))
        install(model)
        assertEquals(count + 1, TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY))
        assertTrue(TranscriptionParking.all(context).isEmpty())
    }

    @Test
    fun `a held call whose recording was deleted meanwhile is dropped by the next kick, no run is queued for it, and the log says so`() = runBlocking {
        listOf("a.ogg", "b.ogg", "c.ogg").forEach { TranscriptionHolds.holdForMissingModel(context, held(it), TranscriptionRunGate.Kind.AFTER_CALL) }
        TranscriptionHolds.existingRecordings = { setOf("a.ogg", "b.ogg") }
        // Held long enough that a missing catalog row means "deleted", not "not written yet".
        TranscriptionHolds.nowMs = { System.currentTimeMillis() + TranscriptionHolds.PRUNE_MIN_AGE_MS + 1 }
        install(model)

        TranscriptionKick.kick(context, TranscriptionKick.Reason.MODEL_READY)

        assertTrue(TranscriptionParking.all(context).isEmpty())
        assertEquals(1, QueueTestKit.infos(context, TranscriptionScheduler.PARKED_WORK_PREFIX + TranscriptionParking.keyOf("a.ogg", true)).size)
        assertTrue("a run was queued for a deleted call", QueueTestKit.infos(context, TranscriptionScheduler.PARKED_WORK_PREFIX + TranscriptionParking.keyOf("c.ogg", true)).isEmpty())
        assertTrue(QueueTestKit.timeline(context).contains("1 recording(s) no longer exist"))
    }

    @Test
    fun `the app start drops the holds of deleted calls BEFORE it releases, so no run is queued for them (L2)`() = runBlocking {
        listOf("a.ogg", "gone.ogg").forEach { TranscriptionHolds.holdForMissingModel(context, held(it), TranscriptionRunGate.Kind.AFTER_CALL) }
        TranscriptionHolds.existingRecordings = { setOf("a.ogg") }
        TranscriptionHolds.nowMs = { System.currentTimeMillis() + TranscriptionHolds.PRUNE_MIN_AGE_MS + 1 }
        install(model)

        TranscriptionAppStart.run(context)

        assertEquals(1, QueueTestKit.infos(context, TranscriptionScheduler.PARKED_WORK_PREFIX + TranscriptionParking.keyOf("a.ogg", true)).size)
        assertTrue(
            "the app start queued a run for a deleted call",
            QueueTestKit.infos(context, TranscriptionScheduler.PARKED_WORK_PREFIX + TranscriptionParking.keyOf("gone.ogg", true)).isEmpty(),
        )
        assertTrue(QueueTestKit.timeline(context).contains("1 recording(s) no longer exist"))
    }

    @Test
    fun `a call held a moment ago is not dropped for missing from the catalog, and neither is anything when the catalog cannot be read`() = runBlocking {
        TranscriptionHolds.holdForMissingModel(context, held("fresh.ogg"), TranscriptionRunGate.Kind.AFTER_CALL)
        TranscriptionHolds.existingRecordings = { emptySet() }
        assertEquals(0, TranscriptionHolds.pruneDeletedModelHolds(context))

        TranscriptionHolds.nowMs = { System.currentTimeMillis() + TranscriptionHolds.PRUNE_MIN_AGE_MS + 1 }
        TranscriptionHolds.existingRecordings = { null }
        assertEquals(0, TranscriptionHolds.pruneDeletedModelHolds(context))

        assertEquals(1, TranscriptionParking.all(context).size)
    }

    // ---- 8: the notice is marked only when shown

    @Test
    fun `a notice that could not be shown is not marked told, says so, and is shown at the next hold once allowed`() = runBlocking {
        shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

        worker("a.ogg").doWork()

        assertNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
        assertTrue(QueueTestKit.timeline(context).contains("model notice not shown"))
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        worker("b.ogg").doWork()
        assertNotNull("never shown once the permission was granted", manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
    }

    @Test
    fun `the app start tells a notice that was never shown, and does not repeat one that was`() = runBlocking {
        shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        worker("a.ogg").doWork()
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.APP_START)
        assertNotNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))

        context.getSystemService(NotificationManager::class.java).cancelAll()
        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.APP_START)
        assertNull("told twice", manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
    }

    // ---- 11: a failed hold write keeps the run

    @Test
    fun `a run whose hold could not be written is kept for a retry, not forgotten`() = runBlocking {
        TranscriptionHolds.recordHold = { _, _ -> throw java.io.IOException("disk full") }
        val w = worker("a.ogg")

        val result = w.doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(TranscriptionDeferrals.Cause.MODEL_MISSING, TranscriptionDeferrals.lastCause(context, w.id))
        assertTrue(QueueTestKit.timeline(context).contains("transcription hold not fully recorded"))
    }

    @Test
    fun `a call whose hold could not be written is queued as an ordinary run`() = runBlocking {
        TranscriptionHolds.recordHold = { _, _ -> throw java.io.IOException("disk full") }

        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "new.ogg")
        TranscriptionScheduler.modelHoldJob?.join()

        assertEquals("the call was lost", 1, QueueTestKit.afterCallInfos(context, "new.ogg").size)
    }

    @Test
    fun appStartPreservesFirstConcurrentModelNotice() = runBlocking {
        assertTrue(ModelRepository.installedModels(context).isEmpty())
        assertTrue(TranscriptionParking.all(context).isEmpty())
        val prefs = context.getSharedPreferences(ModelWaitingNotice.FILE, Context.MODE_PRIVATE)
        val recorded = CountDownLatch(1)
        val finished = CountDownLatch(1)
        TranscriptionHolds.recordHold = { app, record ->
            defaultRecordHold(app, record)
            recorded.countDown()
        }
        val worker = FutureTask {
            try {
                TranscriptionHolds.holdForMissingModel(context, held("first.ogg"), TranscriptionRunGate.Kind.AFTER_CALL)
            } finally {
                finished.countDown()
            }
        }
        // Startup first reads the mark after its empty hold snapshot. Let the worker record and
        // attempt to tell here. Without serialization it finishes before startup clears the mark.
        val original = ModelWaitingNotice.prefsFor
        ModelWaitingNotice.prefsFor = { app ->
            ModelWaitingNotice.prefsFor = original
            Thread(worker).start()
            check(recorded.await(5, TimeUnit.SECONDS))
            finished.await(1, TimeUnit.SECONDS)
            original(app)
        }
        try {
            TranscriptionAppStart.run(context)
            assertTrue(worker.get(5, TimeUnit.SECONDS))
            assertEquals(HoldReason.MODEL, TranscriptionParking.all(context).single().holdReason)
            assertTrue("startup cleared the first told mark", prefs.getBoolean("told", false))
            assertNotNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
        } finally {
            ModelWaitingNotice.prefsFor = original
        }
    }

    @Test
    fun appStartKeepsNoticeForMissingSelection() = runBlocking {
        install(model)
        AppPreferences(context).setTranscriptionModelId(other.id)
        worker("held.ogg").doWork()
        val prefs = context.getSharedPreferences(ModelWaitingNotice.FILE, Context.MODE_PRIVATE)
        assertEquals(HoldReason.MODEL, TranscriptionParking.all(context).single().holdReason)
        assertTrue(prefs.getBoolean("told", false))
        assertNotNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))

        TranscriptionAppStart.run(context)

        assertEquals(HoldReason.MODEL, TranscriptionParking.all(context).single().holdReason)
        assertTrue(prefs.getBoolean("told", false))
        assertNotNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
    }
}
