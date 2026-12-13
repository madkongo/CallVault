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
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.ModelTransferWorker
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.utils.ForegroundPromotion
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 (F-2a): picking a model file that is already installed ends the transfer within milliseconds of its foreground
 * start. The return waits for that start (see ForegroundPromotion for what the 2.10 code does).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelTransferFastExitTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val model = TranscriptionModel.SMALL_Q5_1
    private val modelFile get() = File(ModelRepository.modelsDir(context), model.fileName)

    @Before
    fun setUp() {
        TranscriptionKick.requester = { _, _, _ -> }
        modelFile.parentFile?.mkdirs()
        RandomAccessFile(modelFile, "rw").use { it.setLength(model.sizeBytes) }
    }

    @After
    fun tearDown() {
        modelFile.delete()
        ForegroundPromotion.resetForTest()
        TranscriptionKick.uninstallForTest()
    }

    @Test
    fun `an import that ends at once because the model is already installed waits for the foreground start`() = runBlocking {
        val polls = AtomicInteger()
        val ids = mutableSetOf<Int>()
        ForegroundPromotion.isShown = { _, id -> synchronized(ids) { ids += id }; polls.incrementAndGet() >= 3 }
        val worker = TestListenableWorkerBuilder<ModelTransferWorker>(context)
            .setInputData(workDataOf(ModelTransferWorker.KEY_MODEL_ID to model.id, "op" to "import", "uri" to "content://picked/model.bin"))
            .build()

        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertEquals("returned before the notification was seen", 3, polls.get())
        assertEquals(setOf(HeavyWorkNotification.MODEL_TRANSFER_NOTIFICATION_ID), ids)
    }

    @Test
    fun `a transfer whose foreground start is deferred is retried, and copies nothing`() = runBlocking {
        var now = 0L
        ForegroundPromotion.clock = { now += 400L; now }
        ForegroundPromotion.serviceUp = { true }
        val worker = TestListenableWorkerBuilder<ModelTransferWorker>(context)
            .setInputData(workDataOf(ModelTransferWorker.KEY_MODEL_ID to model.id, "op" to "import", "uri" to "content://picked/model.bin"))
            .build()

        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
    }

    @Test
    fun `a transfer that never started anything does not wait`() = runBlocking {
        val polls = AtomicInteger()
        ForegroundPromotion.isShown = { _, _ -> polls.incrementAndGet(); false }
        val worker = TestListenableWorkerBuilder<ModelTransferWorker>(context)
            .setInputData(workDataOf(ModelTransferWorker.KEY_MODEL_ID to "no-such-model"))
            .build()

        assertEquals(ListenableWorker.Result.failure(), worker.doWork())

        assertEquals(0, polls.get())
    }
}
