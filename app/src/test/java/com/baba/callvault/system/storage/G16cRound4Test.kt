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
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.DriveCopyProtocol.Presence
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16-C round 4 (coordinator: Q36 covers retention and the size cap): a phone copy goes only with STRONG evidence for the Drive copy
 * (our confirmed upload or a recorded proof; a listing never) AND a same-run metadata check of that Drive copy by URI.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G16cRound4Test {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val call = "20240101_101010.000+0200_in_0501111111.ogg"
    private val size = 50_000L
    private val drive get() = DriveSweepHarness.driveUri(call).toString()
    private val MTIME = 1_700_000_000_000L

    @Before
    fun setUp() {
        workManager.start()
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setRetentionDriveDays(0)
        DriveSweepHarness.files[call] = size
        runBlocking { RecordingCatalog.forgetUnconfirmedDriveSizesOnce(context) }
        // Row 27: both folders' marks are read before a phone copy goes; these folders hold no sidecar (an empty, readable folder).
        DurableKeep.ioFactory = { com.baba.callvault.data.userdata.FakeSidecarFolderIo() }
    }

    @After
    fun tearDown() {
        DurableKeep.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
        DriveStillThere.statForTest = null
        RecordingCopyWorker.copierFactory = null
        prefs.setRetentionLocalDays(0)
    }

    private suspend fun row(kind: String?) {
        RecordingDatabase.get(context).recordingDao().upsert(
            RecordingEntry(
                call, localUri = DriveSweepHarness.deviceUri(call).toString(), localSizeBytes = size, driveUri = drive, driveSizeBytes = size,
                lastModified = 1_000L, origin = RecordingOrigin.RECORDED,
                driveEvidenceUri = kind?.let { drive }, driveEvidenceSize = kind?.let { size }, driveEvidenceKind = kind, driveEvidenceMtime = kind?.let { MTIME },
            ),
        )
    }

    private fun retention() = runBlocking {
        prefs.setRetentionLocalDays(1)
        TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork()
    }

    @Test
    fun `4b - an UPLOAD whose Drive copy's lastModified changed is not deleted, and its evidence is downgraded`() = runBlocking<Unit> {
        row(DriveEvidence.UPLOAD)
        DriveStillThere.statForTest = { DriveCopyProtocol.Stat(Presence.PRESENT, size, MTIME + 1) }
        retention()
        assertTrue(call in DriveSweepHarness.files)
        assertEquals(null, RecordingDatabase.get(context).recordingDao().findByName(call)!!.driveEvidenceKind)
    }

    @Test
    fun `4b - no UPLOAD evidence when the provider's size after the upload differs, or its lastModified is unknown`() = runBlocking<Unit> {
        RecordingCatalog.markDrive(context, call, DriveSweepHarness.driveUri(call), size, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        DriveEvidence.record(context, call, DriveSweepHarness.driveUri(call), size, DriveEvidence.UPLOAD, providerSize = size - 1, providerMtime = MTIME)
        assertEquals(null, RecordingDatabase.get(context).recordingDao().findByName(call)!!.driveEvidenceKind)
        DriveEvidence.record(context, call, DriveSweepHarness.driveUri(call), size, DriveEvidence.UPLOAD, providerSize = size, providerMtime = -1L)
        assertEquals(null, RecordingDatabase.get(context).recordingDao().findByName(call)!!.driveEvidenceKind)
        DriveEvidence.record(context, call, DriveSweepHarness.driveUri(call), size, DriveEvidence.UPLOAD, providerSize = size, providerMtime = MTIME)
        assertEquals(MTIME, RecordingDatabase.get(context).recordingDao().findByName(call)!!.driveEvidenceMtime)
    }

    @Test
    fun `a listing-only Drive size never lets retention delete the phone copy`() = runBlocking<Unit> {
        row(kind = null)
        DriveStillThere.statForTest = { DriveCopyProtocol.Stat(Presence.PRESENT, size, MTIME) }
        retention()
        assertTrue(call in DriveSweepHarness.files)
    }

    @Test
    fun `strong evidence but the Drive copy is gone at the same-run check - kept`() = runBlocking<Unit> {
        row(DriveEvidence.UPLOAD)
        DriveStillThere.statForTest = { DriveCopyProtocol.Stat(Presence.GONE, -1L, -1L) }
        retention()
        assertTrue(call in DriveSweepHarness.files)
    }

    @Test
    fun `strong evidence but the Drive copy changed size - kept`() = runBlocking<Unit> {
        row(DriveEvidence.PROOF)
        DriveStillThere.statForTest = { DriveCopyProtocol.Stat(Presence.PRESENT, size - 1, MTIME) }
        retention()
        assertTrue(call in DriveSweepHarness.files)
    }

    @Test
    fun `Drive unreachable at the same-run check - kept`() = runBlocking<Unit> {
        row(DriveEvidence.PROOF)
        DriveStillThere.statForTest = null // Robolectric has no validated network: the real check answers nothing
        retention()
        assertTrue(call in DriveSweepHarness.files)
    }

    @Test
    fun `strong evidence and the Drive copy confirmed by URI in the same run - the phone copy ages out`() = runBlocking<Unit> {
        row(DriveEvidence.PROOF)
        DriveStillThere.statForTest = { uri -> if (uri.toString() == drive) DriveCopyProtocol.Stat(Presence.PRESENT, size, MTIME) else null }
        retention()
        assertFalse(call in DriveSweepHarness.files)
    }

    @Test
    fun `evidence binds to the Drive copy it was taken for, and the cap and UnstarRisk read the same rule`() {
        val strong = RecordingEntry(call, localUri = "l", localSizeBytes = size, driveUri = drive, driveSizeBytes = size,
            origin = RecordingOrigin.RECORDED, driveEvidenceUri = drive, driveEvidenceSize = size, driveEvidenceKind = DriveEvidence.PROOF, driveEvidenceMtime = MTIME)
        assertTrue(RetentionPolicy.deviceCopyMayGo(StorageTarget.DRIVE, strong))
        assertFalse("another Drive copy since", RetentionPolicy.deviceCopyMayGo(StorageTarget.DRIVE, strong.copy(driveUri = "content://other")))
        assertFalse("listing only", RetentionPolicy.deviceCopyMayGo(StorageTarget.BOTH, strong.copy(driveEvidenceKind = null)))
        assertTrue("the size cap treats it as the only copy", StorageCapPolicy.candidateFor(strong.copy(driveEvidenceKind = null), false, StorageTarget.BOTH, "{date}", emptySet())!!.isOnlyCopy)
        assertTrue("device-only keeps its own rule", RetentionPolicy.deviceCopyMayGo(StorageTarget.LOCAL, strong.copy(driveEvidenceKind = null)))
    }

    @Test
    fun `our own upload with the full size confirmed records UPLOAD evidence, a listing stamp records none`() = runBlocking<Unit> {
        RecordingCatalog.recordLocal(context, call, DriveSweepHarness.deviceUri(call), size, 1_000L, RecordingOrigin.RECORDED)
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        RecordingCopyWorker.copierFactory = {
            object : DriveCopier {
                override val where = "upload"
                override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome {
                    val r = DriveCopyProtocol.readCopyRequest(data)!!
                    return DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(SafHelper.CopyResult.Copied(DriveSweepHarness.driveUri(r.name), r.sourceSize), CopyTimings(), r.sourceSize, r.name, MTIME))
                }
                override fun close() = Unit
            }
        }
        val input = Data.Builder().putString(RecordingCopyWorker.KEY_SRC, DriveSweepHarness.deviceUri(call).toString())
            .putString(RecordingCopyWorker.KEY_DEST_FOLDER, DriveSweepHarness.driveTree.toString()).putString(RecordingCopyWorker.KEY_NAME, call)
            .putString(RecordingCopyWorker.KEY_MIME, "audio/ogg").putBoolean(RecordingCopyWorker.KEY_DELETE_LOCAL, false).build()
        TestListenableWorkerBuilder<RecordingCopyWorker>(context).setInputData(input).build().doWork()
        val e = RecordingDatabase.get(context).recordingDao().findByName(call)!!
        assertEquals(DriveEvidence.UPLOAD, e.driveEvidenceKind)
        assertTrue(DriveEvidence.isStrong(e))
        RecordingCatalog.markDrive(context, "listed.ogg", DriveSweepHarness.driveUri("listed.ogg"), size, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        assertEquals(null, RecordingDatabase.get(context).recordingDao().findByName("listed.ogg")!!.driveEvidenceKind)
    }
}
