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
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import com.baba.callvault.transcription.TranscriptionParking.HoldReason
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.ui.navigation.NotificationDestination
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
 * BabApps #576: "After each call" with no speech model and no cloud engine. Through the real worker, the real hold store, the
 * real kick and the real scheduler: the run never goes foreground, never retries, is held until the model arrives, says why
 * in the always-on log, and tells the user once, with a tap that opens the model's place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MissingModelHoldTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val model = TranscriptionModel.DEFAULT
    private val modelFile get() = File(ModelRepository.modelsDir(context), model.fileName)
    private val manager get() = shadowOf(context.getSystemService(NotificationManager::class.java))
    private var foregrounds = 0

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        // A run queued again (a release) goes to the scripted stand-in, so no whisper and no network is touched.
        script.next = { Outcome.SUCCESS }
        QueueTestKit.startWorkManager(workManagerRule, script)
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        TranscriptionWorker.afterCallSimSkip = { _, _, _ -> false }
        TranscriptionScheduler.nothingCanTranscribe = TranscriptionScheduler.realNothingCanTranscribe
        modelFile.delete()
        foregrounds = 0
    }

    @After
    fun tearDown() {
        modelFile.delete()
        TranscriptionHolds.engineReadyNow = defaultEngineReady
        QueueTestKit.reset(context)
    }

    private val defaultEngineReady = TranscriptionHolds.engineReadyNow

    private fun installModelFile() {
        modelFile.parentFile?.mkdirs()
        RandomAccessFile(modelFile, "rw").use { it.setLength(model.sizeBytes) }
        assertTrue(ModelRepository.isInstalled(context, model))
    }

    /** The real worker, with a foreground updater that counts: setForeground is what starts WorkManager's foreground service. */
    private fun worker(name: String?, afterCall: Boolean, tap: Boolean = false, vararg tags: String) =
        TestListenableWorkerBuilder<TranscriptionWorker>(context)
            .setTags(tags.toList())
            .setInputData(
                if (name == null) workDataOf()
                else workDataOf(
                    TranscriptionWorker.KEY_DISPLAY_NAME to name,
                    TranscriptionWorker.KEY_AFTER_CALL to afterCall,
                    TranscriptionWorker.KEY_USER_REQUESTED to tap,
                ),
            )
            .setForegroundUpdater(ForegroundUpdater { _, _, _ -> foregrounds++; SettableFuture.create<Void>().also { it.set(null) } })
            .build()

    @Test
    fun `an after-call run with no model never goes foreground, never retries, and is held`() = runBlocking {
        val w = worker("a.ogg", afterCall = true)

        assertEquals(ListenableWorker.Result.success(), w.doWork())

        assertEquals("the foreground service was started for a run that could not start", 0, foregrounds)
        val held = TranscriptionParking.all(context).single()
        assertEquals(HoldReason.MODEL, held.holdReason)
        assertEquals("a.ogg", held.displayName)
        assertTrue(held.afterCall)
        assertNull("a deferral (a retry) was recorded", TranscriptionDeferrals.lastCause(context, w.id))
    }

    @Test
    fun `a tapped run with no model is held the same way`() = runBlocking {
        val w = worker("t.ogg", afterCall = false, tap = true)

        assertEquals(ListenableWorker.Result.success(), w.doWork())

        assertEquals(0, foregrounds)
        val held = TranscriptionParking.all(context).single()
        assertEquals(HoldReason.MODEL, held.holdReason)
        assertTrue(held.userRequested)
    }

    @Test
    fun `each hold says why in the always-on log`() = runBlocking {
        worker("a.ogg", afterCall = true).doWork()
        worker("b.ogg", afterCall = true).doWork()

        val log = QueueTestKit.timeline(context)
        assertEquals(log, 2, Regex("no speech model and no cloud engine, waiting for one").findAll(log).count())
    }

    @Test
    fun `the user is told once, with a tap to the model, and not again for the next call`() = runBlocking {
        worker("a.ogg", afterCall = true).doWork()

        val n = manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED)
        assertNotNull(n)
        assertEquals(NotificationDestination.ModelNeeded.key, shadowOf(n!!.contentIntent).savedIntent.getStringExtra(NotificationDestination.EXTRA))

        // The user swiped it away: the next held call does not post it again.
        context.getSystemService(NotificationManager::class.java).cancelAll()
        worker("b.ogg", afterCall = true).doWork()
        assertNull("told twice", manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
    }

    @Test
    fun `a model that arrives releases every held run, queued again, and clears the notice`() = runBlocking {
        worker("a.ogg", afterCall = true).doWork()
        worker("b.ogg", afterCall = true).doWork()
        assertNotNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
        installModelFile()

        val released = TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY)

        assertEquals(2, released)
        assertTrue(TranscriptionParking.all(context).isEmpty())
        listOf("a.ogg", "b.ogg").forEach { name ->
            val parked = QueueTestKit.infos(context, TranscriptionScheduler.PARKED_WORK_PREFIX + TranscriptionParking.keyOf(name, true))
            assertEquals("$name was not queued again", 1, parked.size)
        }
        assertNull("the notice outlived the missing model", manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
    }

    @Test
    fun `after the model arrived and went again, the user is told again`() = runBlocking {
        worker("a.ogg", afterCall = true).doWork()
        installModelFile()
        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY)
        modelFile.delete()

        worker("b.ogg", afterCall = true).doWork()

        assertNotNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
    }

    @Test
    fun `the MODEL_READY kick releases the holds`() = runBlocking {
        worker("a.ogg", afterCall = true).doWork()
        installModelFile()

        TranscriptionKick.kick(context, TranscriptionKick.Reason.MODEL_READY)

        assertTrue(TranscriptionParking.all(context).isEmpty())
    }

    @Test
    fun `no other event releases a model hold`() = runBlocking {
        worker("a.ogg", afterCall = true).doWork()
        installModelFile()

        for (trigger in listOf(TranscriptionHolds.Trigger.CALL_END, TranscriptionHolds.Trigger.COOLED, TranscriptionHolds.Trigger.SAVER_OFF, TranscriptionHolds.Trigger.HELD_CHECK)) {
            TranscriptionHolds.release(context, trigger)
        }

        assertEquals(1, TranscriptionParking.all(context).size)
    }

    @Test
    fun `the app start releases a model hold only when the model is there now`() = runBlocking {
        worker("a.ogg", afterCall = true).doWork()

        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.APP_START)
        assertEquals("released with no model", 1, TranscriptionParking.all(context).size)
        assertNotNull("the notice went with a release that did not happen", manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))

        installModelFile()
        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.APP_START)
        assertTrue(TranscriptionParking.all(context).isEmpty())
    }

    @Test
    fun `a release with the model still missing runs once and is held again, with no foreground and no retry`() = runBlocking {
        worker("a.ogg", afterCall = true).doWork()
        // An event that releases it with no model there (an import that failed late): the run ends at the same early exit.
        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY)

        val again = worker("a.ogg", afterCall = true)
        assertEquals(ListenableWorker.Result.success(), again.doWork())

        assertEquals(0, foregrounds)
        assertEquals(HoldReason.MODEL, TranscriptionParking.all(context).single().holdReason)
    }

    @Test
    fun `a model hold is released by nothing else than a model, and other holds are untouched by a model release`() = runBlocking {
        TranscriptionParking.park(context, TranscriptionParking.Parked("c.ogg", null, false, null, afterCall = true, holdReason = HoldReason.CALL, heldAtMs = 1L))
        worker("a.ogg", afterCall = true).doWork()
        installModelFile()

        TranscriptionHolds.release(context, TranscriptionHolds.Trigger.MODEL_READY)

        assertEquals(listOf(HoldReason.CALL), TranscriptionParking.all(context).map { it.holdReason })
    }

    @Test
    fun `the call-end scheduler queues no run while nothing can transcribe, and holds the call for the model`() = runBlocking {
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "new.ogg")
        TranscriptionScheduler.modelHoldJob?.join()

        assertTrue("a run was queued that could not start", QueueTestKit.afterCallInfos(context, "new.ogg").isEmpty())
        val held = TranscriptionParking.all(context).single()
        assertEquals(HoldReason.MODEL, held.holdReason)
        assertEquals("new.ogg", held.displayName)
        assertTrue(held.afterCall)
        assertNotNull(manager.getNotification(TranscriptNotifier.ID_MODEL_NEEDED))
        assertTrue(QueueTestKit.timeline(context).contains("no speech model and no cloud engine"))
    }

    @Test
    fun `with a model the call-end scheduler queues the run as before`() = runBlocking {
        installModelFile()

        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "new.ogg")

        assertEquals(1, QueueTestKit.afterCallInfos(context, "new.ogg").size)
        assertTrue(TranscriptionParking.all(context).isEmpty())
    }

    @Test
    fun `a model that lands between the choice and the hold is released at once`() = runBlocking {
        val asked = mutableListOf<TranscriptionKick.Reason>()
        TranscriptionKick.requester = { _, reason, _ -> asked += reason }
        TranscriptionHolds.engineReadyNow = { _, _ -> true }

        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, "new.ogg")
        TranscriptionScheduler.modelHoldJob?.join()

        assertTrue(asked.toString(), TranscriptionKick.Reason.MODEL_READY in asked)
    }

    @Test
    fun `the nightly sweep still retries as one-time work, not as a hold, and never goes foreground`() = runBlocking {
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)

        assertEquals(ListenableWorker.Result.success(), worker(null, afterCall = false, tap = false, TranscriptionScheduler.TAG_PERIODIC).doWork())

        assertEquals(0, foregrounds)
        assertTrue(TranscriptionParking.all(context).isEmpty())
        assertEquals(1, QueueTestKit.infos(context, TranscriptionScheduler.SWEEP_RETRY_WORK_NAME).size)
    }

    // ---- BabApps #576 round 4: a promotion that is deferred ends the run with a retry, before anything is loaded

    @Test
    fun `an after-call run whose foreground start is deferred retries, starts no service and loads nothing`() = runBlocking {
        installModelFile()
        var now = 0L
        com.baba.callvault.utils.ForegroundPromotion.clock = { now += 400L; now }
        com.baba.callvault.utils.ForegroundPromotion.serviceUp = { true }
        try {
            val w = worker("a.ogg", afterCall = true)

            assertEquals(androidx.work.ListenableWorker.Result.retry(), w.doWork())

            assertEquals("the foreground service was started behind a stop that was on its way", 0, foregrounds)
            assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("foreground start deferred after"))
        } finally {
            com.baba.callvault.utils.ForegroundPromotion.resetForTest()
        }
    }

    // ---- BabApps #576 round 5: each worker's handling of a deferral (A6), and a hold log that reads only in part (A3)

    /** Every first promotion is deferred at once: the service reads up and WorkManager's queue never drains, so no STOP is sent. */
    private fun deferEveryPromotion() {
        var now = 0L
        com.baba.callvault.utils.ForegroundPromotion.clock = { now += 400L; now }
        com.baba.callvault.utils.ForegroundPromotion.serviceUp = { true }
        com.baba.callvault.utils.ForegroundServiceStop.drain = { _, _ -> com.baba.callvault.utils.ForegroundServiceStop.Drain.TIMED_OUT }
    }

    @Test
    fun `a tapped run whose foreground start is deferred retries, starts no service and loads nothing`() = runBlocking {
        installModelFile()
        deferEveryPromotion()
        try {
            val w = worker("a.ogg", afterCall = false, tap = true)

            assertEquals(androidx.work.ListenableWorker.Result.retry(), w.doWork())

            assertEquals("the foreground service was started for a deferred run", 0, foregrounds)
            assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("foreground start deferred after"))
        } finally {
            com.baba.callvault.utils.ForegroundPromotion.resetForTest()
        }
    }

    @Test
    fun `the nightly sweep whose foreground start is deferred succeeds and queues its one-time retry`() = runBlocking {
        installModelFile()
        AppPreferences(context).setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        deferEveryPromotion()
        try {
            val w = worker("a.ogg", afterCall = false, tap = false, TranscriptionScheduler.TAG_PERIODIC)

            assertEquals(ListenableWorker.Result.success(), w.doWork())

            assertEquals(0, foregrounds)
            assertEquals(1, QueueTestKit.infos(context, TranscriptionScheduler.SWEEP_RETRY_WORK_NAME).size)
        } finally {
            com.baba.callvault.utils.ForegroundPromotion.resetForTest()
        }
    }

    @Test
    fun `a run whose hold cannot be added to a log that reads only in part keeps its retry and leaves no hold line`() = runBlocking {
        val log = ModelHoldLog.fileFor(context)
        log.parentFile?.mkdirs()
        log.writeText(listOf("x", "y").joinToString("") { "\n" + org.json.JSONObject().put("key", "a:$it.ogg").put("name", "$it.ogg").put("afterCall", true).put("holdReason", "MODEL") })
        val firstLine = log.readText().split("\n").drop(1).first().length + 2
        // A new process (nothing cached), on a disk that fails part-way through the log at every read.
        ModelHoldLog.resetForTest()
        ModelHoldLog.readerFor = { f ->
            val inner = f.reader(Charsets.UTF_8)
            var given = 0
            object : java.io.Reader() {
                override fun read(buffer: CharArray, off: Int, len: Int): Int {
                    if (given >= firstLine) throw java.io.IOException("disk")
                    val n = inner.read(buffer, off, minOf(len, firstLine - given))
                    if (n > 0) given += n
                    return n
                }
                override fun close() = inner.close()
            }
        }
        val before = log.readText()

        repeat(2) {
            assertEquals(ListenableWorker.Result.retry(), worker("a.ogg", afterCall = true).doWork())
        }

        // The run's own clear may append a tombstone for its key (a removal after a partial read reaches the file); a hold record never.
        val added = log.readText().removePrefix(before)
        assertTrue("a hold line was left for a hold that was reported as not written: $added", added.lines().none { it.contains("\"key\"") })
        assertEquals(0, foregrounds)
        assertTrue(QueueTestKit.timeline(context), QueueTestKit.timeline(context).contains("transcription hold record not written"))
    }
}
