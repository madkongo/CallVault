/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.testing.SourceBlock
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.transcription.model.ModelDownloadWorker
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/**
 * G10-F r3 (R2-M1): the red "Transcription can't run" note is read again when the cause can change while the screen is open: a
 * model download or import finishing (their unique work) and the screen resuming (a cloud key set up elsewhere). One collection,
 * as the screen holds it: note shown, the model installs, the note goes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptionCannotRunNoteLiveTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val model get() = TranscriptionModel.fromId(prefs.getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT
    private val modelFile get() = File(ModelRepository.modelsDir(context), model.fileName)

    /** Stands in for the download that just finished. */
    class Done(context: Context, params: WorkerParameters) : Worker(context, params) {
        override fun doWork(): Result = Result.success()
    }

    @Before
    fun setUp() {
        workManagerRule.start(IsolatedWorkManagerRule.synchronousConfiguration())
        prefs.setStorageTarget(StorageTarget.DRIVE)
        prefs.setTranscriptionMode(TranscriptionMode.AUTOMATIC)
        prefs.setTranscriptionService(TranscriptionService.ON_DEVICE)
        modelFile.delete()
    }

    @After
    fun tearDown() {
        modelFile.delete()
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setTranscriptionMode(TranscriptionMode.MANUAL)
        prefs.setTranscriptionService(TranscriptionService.ON_DEVICE)
    }

    private suspend fun Channel<Int?>.next(): Int? = withTimeout(10_000) { receive() }

    @Test
    fun `the note goes when the model finishes downloading, without leaving the screen`() = runBlocking {
        val seen = Channel<Int?>(Channel.UNLIMITED)
        val job = launch(Dispatchers.IO) { TranscriptionCannotRunNote.flow(context, MutableSharedFlow()).collect { seen.send(it) } }
        assertEquals(R.string.transcription_cannot_run_model_drive, seen.next())

        RandomAccessFile(modelFile, "rw").use { it.setLength(model.sizeBytes) }
        WorkManager.getInstance(context).enqueueUniqueWork(
            ModelDownloadWorker.workNameFor(model), ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<Done>().build(),
        ).result.get()

        var last: Int? = R.string.transcription_cannot_run_model_drive
        while (last != null) last = seen.next()
        job.cancel()
    }

    @Test
    fun `a resume reads it again (a cloud service set up elsewhere)`() = runBlocking {
        prefs.setTranscriptionService(TranscriptionService.GROQ)
        val resumes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val seen = Channel<Int?>(Channel.UNLIMITED)
        val job = launch(Dispatchers.IO) { TranscriptionCannotRunNote.flow(context, resumes).collect { seen.send(it) } }
        assertEquals(R.string.transcription_cannot_run_cloud_drive, seen.next())

        prefs.setTranscriptionService(TranscriptionService.ON_DEVICE)
        RandomAccessFile(modelFile, "rw").use { it.setLength(model.sizeBytes) }
        resumes.emit(Unit)

        var last: Int? = R.string.transcription_cannot_run_cloud_drive
        while (last != null) last = seen.next()
        job.cancel()
    }

    @Test
    fun `the mode note collects the live note and re-reads on resume`() {
        val note = SourceBlock.after("ui/screens/SettingsTranscriptionSection.kt", Regex("""fun TranscriptionModeNote\("""))
        assertTrue("the note is not the live flow", note.contains("TranscriptionCannotRunNote.flow("))
        assertTrue("no re-read on resume", note.contains("Lifecycle.Event.ON_RESUME"))
    }
}
