/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.merge.CallBusy
import com.baba.callvault.data.merge.TestHolds
import com.baba.callvault.data.recordings.DrivePresencePass
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.DriveCopyProtocol.ProofMode
import com.baba.callvault.system.storage.DriveCopyProtocol.Verify
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #582, round 4: a call a merge or un-merge claims while a Drive upload, the sweep, the move step or the retention sweep is already
 * working on it keeps its phone copy and gets no Drive stamp. The claim lands in the middle of the real workers (a copier stand-in claims it
 * during the upload), so the check right before the stamp and the delete is what is under test, not the one at the start. A busy start of the
 * copy worker queues it afresh and spends none of its failure attempts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UploadClaimedMidwayTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val call = "20240101_101010.000+0200_in_0501111111.ogg"
    private val size = 50_000L
    private var claim: CallBusy.Claim? = null

    /** The harness copier, claiming [call] in the middle of its upload when [claimDuringCopy] says so. */
    private inner class Copier(val claimDuringCopy: Boolean) : DriveCopier {
        val harness = DriveSweepHarness.Copier()
        override val where = "claiming copier"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome {
            if (what == DriveCopyProtocol.MSG_COPY && claimDuringCopy && claim == null) claim = TestHolds.hold(context, listOf(call), draining = true) // a run that claims now drains first (D4)
            return harness.call(what, data, timeoutMs)
        }
        override fun close() = Unit
    }

    private class Device : MoveProof.DeviceSide {
        val deleted = ArrayList<Uri>()
        override fun key(uri: Uri, size: Long, mode: ProofMode) = "key"
        override fun reRead(uri: Uri) = 50_000L to 1_000L
        override fun delete(uri: Uri, name: String): Boolean { deleted += uri; DriveSweepHarness.files.remove(name); return true }
    }

    @Before
    fun setUp() {
        workManager.start()
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setStorageTarget(StorageTarget.DRIVE)
        CopyProof.networkForTest = { DrivePresencePass.Network(true, true) }
        CopyProof.deviceForTest = Device()
        runBlocking {
            DriveSweepHarness.files[call] = size
            RecordingCatalog.recordLocal(context, call, DriveSweepHarness.deviceUri(call), size, 1_000L, RecordingOrigin.RECORDED)
        }
    }

    @After
    fun tearDown() {
        claim?.let { TestHolds.release(context, it) }
        TestHolds.reset()
        RecordingCopyWorker.copierFactory = null
        SyncSweepWorker.copierFactory = null
        CopyProof.networkForTest = null
        CopyProof.deviceForTest = null
    }

    private suspend fun row() = RecordingDatabase.get(context).recordingDao().findByName(call)!!

    private fun afterCallCopy(): ListenableWorker.Result = runBlocking {
        val input = Data.Builder()
            .putString(RecordingCopyWorker.KEY_SRC, DriveSweepHarness.deviceUri(call).toString())
            .putString(RecordingCopyWorker.KEY_DEST_FOLDER, DriveSweepHarness.driveTree.toString())
            .putString(RecordingCopyWorker.KEY_NAME, call)
            .putString(RecordingCopyWorker.KEY_MIME, "audio/ogg")
            .putBoolean(RecordingCopyWorker.KEY_DELETE_LOCAL, true)
            .build()
        TestListenableWorkerBuilder<RecordingCopyWorker>(context).setInputData(input).build().doWork()
    }

    private fun sweep() = runBlocking {
        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
    }

    // ---- the after-call copy ----

    @Test
    fun `an upload a merge claims midway stamps its Drive copy under its lease but keeps the phone copy (T5)`() = runBlocking<Unit> {
        RecordingCopyWorker.copierFactory = { Copier(claimDuringCopy = true) }

        afterCallCopy()

        assertTrue("the phone copy is still there", call in DriveSweepHarness.files)
        assertNotNull("the lease lets the stamp through while the claim drains", row().driveUri)
        assertEquals(DriveSweepHarness.deviceUri(call).toString(), row().localUri)
    }

    @Test
    fun `the same upload with no claim deletes the phone copy after the proof (the control)`() = runBlocking<Unit> {
        RecordingCopyWorker.copierFactory = { Copier(claimDuringCopy = false) }

        afterCallCopy()

        assertFalse(call in DriveSweepHarness.files)
    }

    @Test
    fun `a copy that starts while the call is claimed is queued afresh, not retried, and uploads nothing`() = runBlocking<Unit> {
        val copier = Copier(claimDuringCopy = false)
        RecordingCopyWorker.copierFactory = { copier }
        claim = TestHolds.hold(context, listOf(call))

        val result = afterCallCopy()

        assertEquals("a wait is not a failed attempt: success, never retry()", ListenableWorker.Result.success(), result)
        assertTrue("nothing was uploaded", copier.harness.copies.isEmpty())
        val queued = WorkManager.getInstance(context).getWorkInfosForUniqueWork(StorageRouter.copyWorkName(call)).get()
        assertTrue("a fresh copy waits in the queue: $queued", queued.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED })
        assertTrue(call in DriveSweepHarness.files)
    }

    // ---- the sweep ----

    @Test
    fun `a sweep upload a merge claims midway stamps under its lease but keeps the phone copy (T5)`() = runBlocking<Unit> {
        SyncSweepWorker.copierFactory = { Copier(claimDuringCopy = true) }

        sweep()

        assertTrue(call in DriveSweepHarness.files)
        assertNotNull(row().driveUri)
    }

    @Test
    fun `the same sweep with no claim deletes the phone copy (the control)`() = runBlocking<Unit> {
        SyncSweepWorker.copierFactory = { Copier(claimDuringCopy = false) }

        sweep()

        assertFalse(call in DriveSweepHarness.files)
    }

    @Test
    fun `a sweep does not upload a call that is claimed before it starts`() = runBlocking<Unit> {
        val copier = Copier(claimDuringCopy = false)
        SyncSweepWorker.copierFactory = { copier }
        claim = TestHolds.hold(context, listOf(call))

        sweep()

        assertTrue(copier.harness.copies.isEmpty())
        assertTrue(call in DriveSweepHarness.files)
    }

    // ---- the move step ----

    private fun moveProof(device: Device, now: Long) = MoveProof(
        context, Copier(claimDuringCopy = false), now = { now }, inCall = { false }, stopped = { false }, journal = { },
        network = { DrivePresencePass.Network(validated = true, unmetered = true) }, elapsed = { 0L }, mode = ProofMode.DOWNLOADED, device = device,
    )

    private val hour = 3_600_000L

    private suspend fun moveCandidates(now: Long): List<MoveProof.Candidate> {
        RecordingCatalog.markDrive(context, call, DriveSweepHarness.driveUri(call), size, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        return listOf(MoveProof.Candidate(call, DriveSweepHarness.deviceUri(call), size, 1_000L, DriveSweepHarness.driveUri(call), size, now - 25 * hour))
    }

    @Test
    fun `the move step does not stamp or delete a call claimed after its walk began`() = runBlocking<Unit> {
        val now = 1_800_000_000_000L
        val device = Device()
        val candidates = moveCandidates(now)
        claim = TestHolds.hold(context, listOf(call))

        val report = moveProof(device, now).run(candidates)

        assertEquals(0, report.moved)
        assertTrue("the phone copy was not deleted", device.deleted.isEmpty())
        assertEquals(DriveSweepHarness.deviceUri(call).toString(), row().localUri)
    }

    @Test
    fun `the move step moves the same call when it is free (the control)`() = runBlocking<Unit> {
        val now = 1_800_000_000_000L
        val device = Device()

        val report = moveProof(device, now).run(moveCandidates(now))

        assertEquals(1, report.moved)
        assertEquals(1, device.deleted.size)
    }

    // ---- retention ----

    @Test
    fun `retention's delete is not run for a claimed call and is run for a free one`() = runBlocking<Unit> {
        val worker = TestListenableWorkerBuilder<RetentionSweepWorker>(context).build()
        var ran = 0
        val uri = DriveSweepHarness.deviceUri(call)
        claim = TestHolds.hold(context, listOf(call))

        val whileClaimed = worker.lockedDelete(call, uri) { ran++; true }
        claim?.let { TestHolds.release(context, it) }; claim = null
        val whenFree = worker.lockedDelete(call, uri) { ran++; true }

        assertFalse(whileClaimed)
        assertTrue(whenFree)
        assertEquals("the delete ran once, for the free call only", 1, ran)
    }
}
