/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.data.recordings.DrivePresencePass
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.DriveCopyProtocol.ProofMode
import com.baba.callvault.system.storage.DriveCopyProtocol.Verify
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.QueueTestKit
import com.baba.callvault.transcription.TranscriptionPendingNames
import com.baba.callvault.transcription.TranscriptionScheduler
import com.baba.callvault.transcription.TranscriptionWorkList
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/**
 * G10-F r4 (R3-M2): the Immediate + Drive-only copy after a call removes the phone copy only when no transcription still needs it,
 * asked for that one name right before the delete ([com.baba.callvault.system.storage.AfterCallPending.pendingNow], the same
 * question T4's MoveProof asks). Pending or unknown keeps the phone copy; the regular move takes it later. Through the real copy
 * worker, scheduler and binding.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImmediateCopyPendingTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val call = "20240101_101010.000+0200_in_0501111111.ogg"
    private val size = 50_000L
    private val model get() = TranscriptionModel.fromId(prefs.getTranscriptionModelId()) ?: TranscriptionModel.DEFAULT
    private val modelFile get() = File(ModelRepository.modelsDir(context), model.fileName)

    private class Copier : DriveCopier {
        override val where = "r4 copier"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome = when (what) {
            DriveCopyProtocol.MSG_COPY -> {
                val r = DriveCopyProtocol.readCopyRequest(data)!!
                DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(SafHelper.CopyResult.Copied(DriveSweepHarness.driveUri(r.name), r.sourceSize), CopyTimings(), r.sourceSize, r.name))
            }
            DriveCopyProtocol.MSG_VERIFY -> DriveCopyClient.Outcome.Reply(DriveCopyProtocol.verifyReply(Verify.VERIFIED, 1L, 1L))
            DriveCopyProtocol.MSG_LIST -> DriveCopyClient.Outcome.Reply(DriveCopyProtocol.listReply(DriveCopyProtocol.Listing(emptyList(), emptyList(), emptyList())))
            else -> DriveCopyClient.Outcome.Died
        }
        override fun close() = Unit
    }

    private class Device : MoveProof.DeviceSide {
        override fun key(uri: android.net.Uri, size: Long, mode: ProofMode) = "key"
        override fun reRead(uri: android.net.Uri) = 50_000L to 1_000L
        override fun delete(uri: android.net.Uri, name: String) = false
    }

    @Before
    fun setUp() {
        QueueTestKit.reset(context, rows = listOf(call))
        QueueTestKit.startWorkManager(workManager, QueueTestKit.Script())
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        prefs.setStorageTarget(StorageTarget.DRIVE)
        CopyProof.networkForTest = { DrivePresencePass.Network(true, true) }
        CopyProof.deviceForTest = Device()
        AfterCallPendingSeam.binding = TranscriptionPendingNames
        TranscriptionPendingNames.resetForTest()
        RandomAccessFile(modelFile, "rw").use { it.setLength(model.sizeBytes) }
        runBlocking {
            DriveSweepHarness.files[call] = size
            RecordingCatalog.recordLocal(context, call, DriveSweepHarness.deviceUri(call), size, 1_000L, RecordingOrigin.RECORDED)
        }
    }

    @After
    fun tearDown() {
        AfterCallPendingSeam.binding = AfterCallPendingSeam.DEFAULT
        TranscriptionPendingNames.resetForTest()
        RecordingCopyWorker.copierFactory = null
        CopyProof.networkForTest = null
        CopyProof.deviceForTest = null
        modelFile.delete()
        prefs.setStorageTarget(StorageTarget.LOCAL)
        QueueTestKit.reset(context, rows = listOf(call))
    }

    private fun afterCallCopy() = runBlocking {
        RecordingCopyWorker.copierFactory = { Copier() }
        val input = Data.Builder()
            .putString(RecordingCopyWorker.KEY_SRC, DriveSweepHarness.deviceUri(call).toString())
            .putString(RecordingCopyWorker.KEY_DEST_FOLDER, DriveSweepHarness.driveTree.toString())
            .putString(RecordingCopyWorker.KEY_NAME, call)
            .putString(RecordingCopyWorker.KEY_MIME, "audio/ogg")
            .putBoolean(RecordingCopyWorker.KEY_DELETE_LOCAL, true)
            .build()
        TestListenableWorkerBuilder<RecordingCopyWorker>(context).setInputData(input).build().doWork()
    }

    private suspend fun row() = RecordingDatabase.get(context).recordingDao().findByName(call)!!

    @Test
    fun `an after-call transcription still queued keeps the phone copy, even with the upload proven`() = runBlocking<Unit> {
        prefs.setTranscriptionMode(TranscriptionMode.AFTER_EACH_CALL)
        TranscriptionScheduler.transcribeAfterCallIfEnabled(context, call)

        afterCallCopy()

        assertTrue("the phone copy was deleted under a queued transcription", call in DriveSweepHarness.files)
        assertEquals(DriveSweepHarness.deviceUri(call).toString(), row().localUri)
        assertTrue(DriveCopyJournal.readForReport(context).orEmpty().contains("a transcription still needs it"))
    }

    @Test
    fun `nothing pending - the proven copy is removed as before`() = runBlocking<Unit> {
        afterCallCopy()

        assertFalse(call in DriveSweepHarness.files)
        assertNull(row().localUri)
    }

    @Test
    fun `unknown keeps the phone copy`() = runBlocking<Unit> {
        TranscriptionWorkList.unreadForTest = true

        afterCallCopy()

        assertTrue(call in DriveSweepHarness.files)
    }
}
