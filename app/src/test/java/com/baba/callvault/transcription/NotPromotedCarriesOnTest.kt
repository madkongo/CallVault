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
import com.baba.callvault.utils.ForegroundTestWorld
import com.baba.callvault.utils.NotPromoted
import com.baba.callvault.utils.PromotionDeferred
import com.baba.callvault.utils.isDeferredPromotion
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 r6 (design D9, D12, §6 T21): a run that goes on without the foreground ([NotPromoted]: Processor unreadable, restricted,
 * stopped, or the deferral limit) does its work like a refused start; only a [PromotionDeferred] holds or retries it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotPromotedCarriesOnTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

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
        ForegroundTestWorld.reset()
        TranscriptionKick.uninstallForTest()
    }

    @Test
    fun `T21 a NotPromoted outcome is not a deferral, a PromotionDeferred is`() {
        assertFalse(Result.failure<Unit>(NotPromoted(ForegroundPromotion.NotPromotedCause.DEFER_LIMIT)).isDeferredPromotion())
        assertTrue(Result.failure<Unit>(PromotionDeferred(ForegroundPromotion.DeferCause.OWED_STOP)).isDeferredPromotion())
    }

    @Test
    fun `T21b a transfer that goes on without the foreground does its work and is not retried`() = runBlocking {
        ForegroundTestWorld.seamMissing()
        val worker = TestListenableWorkerBuilder<ModelTransferWorker>(context)
            .setInputData(workDataOf(ModelTransferWorker.KEY_MODEL_ID to model.id, "op" to "import", "uri" to "content://picked/model.bin"))
            .build()

        assertEquals(ListenableWorker.Result.success(), worker.doWork())
    }
}
