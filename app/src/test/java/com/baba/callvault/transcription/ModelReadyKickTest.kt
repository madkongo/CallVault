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
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit.Outcome
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.ModelTransferWorker
import com.baba.callvault.transcription.model.TranscriptionModel
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10-B r2b: a model restored through [ModelTransferWorker] resolves MODEL_MISSING exactly like a finished download: the
 * run waiting for it is kicked once. Through the real transfer worker, the real kick hook and the WorkManager test driver.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelReadyKickTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val script = QueueTestKit.Script()
    private val asked = mutableListOf<Pair<TranscriptionKick.Reason, UUID?>>()
    private val model = TranscriptionModel.SMALL_Q5_1
    private val modelFile get() = File(ModelRepository.modelsDir(context), model.fileName)

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        QueueTestKit.startWorkManager(workManagerRule, script)
        TranscriptionKick.requester = { _, reason, self -> asked += reason to self }
    }

    @After
    fun tearDown() {
        modelFile.delete()
        QueueTestKit.reset(context)
    }

    /** The model file as an import leaves it: present at its full size (sparse, so the test stays small on disk). */
    private fun installModelFile() {
        modelFile.parentFile?.mkdirs()
        RandomAccessFile(modelFile, "rw").use { it.setLength(model.sizeBytes) }
        assertEquals(true, ModelRepository.isInstalled(context, model))
    }

    @Test
    fun `a model restored by the transfer worker kicks the run that waited for it, once`() = runBlocking {
        script.cause = TranscriptionDeferrals.Cause.MODEL_MISSING
        script.next = { Outcome.DEFER }
        TranscriptionScheduler.runNow(context, "A.ogg", userRequested = true)
        val waiting = QueueTestKit.tapInfos(context, "A.ogg").single().id
        script.next = { Outcome.SUCCESS }
        installModelFile()

        val restore = TestListenableWorkerBuilder<ModelTransferWorker>(context)
            .setInputData(workDataOf(ModelTransferWorker.KEY_MODEL_ID to model.id, "op" to "import", "uri" to "content://picked/model.bin"))
            .build()
        assertEquals(ListenableWorker.Result.success(), restore.doWork())

        assertEquals("the restore asked for no MODEL_READY kick", listOf(TranscriptionKick.Reason.MODEL_READY to null), asked)
        assertEquals(1, asked.sumOf { (reason, self) -> TranscriptionKick.kick(context, reason, self) })
        assertNotEquals(waiting, QueueTestKit.tapInfos(context, "A.ogg").single().id)
        assertEquals("kicked more than once", 0, TranscriptionKick.kick(context, TranscriptionKick.Reason.MODEL_READY))
    }
}
