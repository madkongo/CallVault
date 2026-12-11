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
 * G16-C round 3 (rv-g16c-r1-general "Round 2": R2-H1, Q36 on every path, R2-L1, R2-L2), through the real workers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G16cRound3Test {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val call = "20240101_101010.000+0200_in_0501111111.ogg"
    private val size = 50_000L

    /** The `:drive` copier: MSG_COPY answers [copyResult] (with the device size), MSG_VERIFY answers [verify]. */
    private class Copier(var copyResult: (DriveCopyProtocol.Request) -> SafHelper.CopyResult, var verify: Verify) : DriveCopier {
        val verifies = ArrayList<String>()
        override val where = "round-3 copier"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome = when (what) {
            DriveCopyProtocol.MSG_COPY -> {
                val r = DriveCopyProtocol.readCopyRequest(data)!!
                DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(copyResult(r), CopyTimings(), r.sourceSize, r.name))
            }
            DriveCopyProtocol.MSG_VERIFY -> {
                verifies += DriveCopyProtocol.readVerifyRequest(data)!!.uri.toString()
                DriveCopyClient.Outcome.Reply(DriveCopyProtocol.verifyReply(verify, 1L, 1L))
            }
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

    private val alreadyThere: (DriveCopyProtocol.Request) -> SafHelper.CopyResult = { SafHelper.CopyResult.AlreadyPresent(DriveSweepHarness.driveUri(it.name)) }
    private val copied: (DriveCopyProtocol.Request) -> SafHelper.CopyResult = { SafHelper.CopyResult.Copied(DriveSweepHarness.driveUri(it.name), it.sourceSize) }

    @Before
    fun setUp() {
        workManager.start()
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        CopyProof.networkForTest = { DrivePresencePass.Network(true, true) }
        CopyProof.deviceForTest = Device()
        runBlocking {
            DriveSweepHarness.files[call] = size
            RecordingCatalog.recordLocal(context, call, DriveSweepHarness.deviceUri(call), size, 1_000L, RecordingOrigin.RECORDED)
        }
    }

    @After
    fun tearDown() {
        RecordingCopyWorker.copierFactory = null
        SyncSweepWorker.copierFactory = null
        CopyProof.networkForTest = null
        CopyProof.deviceForTest = null
        prefs.setRetentionLocalDays(0)
    }

    private fun afterCallCopy(copier: Copier, deleteLocal: Boolean, fromCatchUp: Boolean) = runBlocking {
        RecordingCopyWorker.copierFactory = { copier }
        val input = Data.Builder()
            .putString(RecordingCopyWorker.KEY_SRC, DriveSweepHarness.deviceUri(call).toString())
            .putString(RecordingCopyWorker.KEY_DEST_FOLDER, DriveSweepHarness.driveTree.toString())
            .putString(RecordingCopyWorker.KEY_NAME, call)
            .putString(RecordingCopyWorker.KEY_MIME, "audio/ogg")
            .putBoolean(RecordingCopyWorker.KEY_DELETE_LOCAL, deleteLocal)
            .putBoolean(RecordingCopyWorker.KEY_FROM_CATCH_UP, fromCatchUp)
            .build()
        TestListenableWorkerBuilder<RecordingCopyWorker>(context).setInputData(input).build().doWork()
    }

    private suspend fun row() = RecordingDatabase.get(context).recordingDao().findByName(call)!!

    @Test
    fun `R2-H1 - a catch-up copy that finds the name in Drive records no size without a proof, and retention the same night keeps the phone copy`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.BOTH)
        afterCallCopy(Copier(alreadyThere, Verify.DIFFERENT), deleteLocal = false, fromCatchUp = true)
        assertNull("unverified: no size", row().driveSizeBytes)
        assertFalse(RetentionPolicy.deviceCopyMayGo(StorageTarget.BOTH, row()))
        RecordingCatalog.forgetUnconfirmedDriveSizesOnce(context)
        prefs.setRetentionLocalDays(1)
        TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork()
        assertTrue("the phone copy survives retention", call in DriveSweepHarness.files)
        assertEquals(DriveSweepHarness.deviceUri(call).toString(), row().localUri)
    }

    @Test
    fun `Q36 - the after-call copy in Drive-only mode never deletes on a name lookup without a proof`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        CopyProof.networkForTest = { DrivePresencePass.Network(true, unmetered = false) } // no proof possible
        afterCallCopy(Copier(alreadyThere, Verify.VERIFIED), deleteLocal = true, fromCatchUp = false)
        assertTrue(call in DriveSweepHarness.files)
        assertNull(row().driveSizeBytes)
    }

    @Test
    fun `Q36 - the after-call copy deletes only after a VERIFIED proof in the same run`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        val different = Copier(copied, Verify.DIFFERENT)
        afterCallCopy(different, deleteLocal = true, fromCatchUp = false)
        assertEquals("a proof was asked", 1, different.verifies.size)
        assertTrue("DIFFERENT keeps it", call in DriveSweepHarness.files)
        afterCallCopy(Copier(copied, Verify.VERIFIED), deleteLocal = true, fromCatchUp = false)
        assertFalse("VERIFIED lets it go", call in DriveSweepHarness.files)
        assertNull(row().localUri)
    }

    @Test
    fun `Q36 - a found-by-name copy that this run proves gets its size`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.BOTH)
        afterCallCopy(Copier(alreadyThere, Verify.VERIFIED), deleteLocal = false, fromCatchUp = true)
        assertEquals(size, row().driveSizeBytes)
    }

    @Test
    fun `Q36 - the sweep's Drive-only copy keeps the phone copy without a VERIFIED proof`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        SyncSweepWorker.copierFactory = { Copier(copied, Verify.DIFFERENT) }
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
        assertTrue(call in DriveSweepHarness.files)
        SyncSweepWorker.copierFactory = { Copier(copied, Verify.VERIFIED) }
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
        assertFalse(call in DriveSweepHarness.files)
    }

    @Test
    fun `R2-L1 - a Daily sweep a little late is not waiting for Wi-Fi`() {
        val r = listOf(RecordingEntry("n.ogg", localUri = "u", lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
        val t5 = FileOwnership.of(r.associate { it.displayName to it.origin }, emptySet(), "{date}")
        val due = 10_000L
        assertEquals(0, DriveWifiWait.waitingCount(true, StorageTarget.BOTH, SyncScheduleMode.DAILY, due, 0L, r, t5, emptySet(), now = due + 60_000L))
        assertEquals(1, DriveWifiWait.waitingCount(true, StorageTarget.BOTH, SyncScheduleMode.DAILY, due, 0L, r, t5, emptySet(), now = due + DriveWifiWait.SCHEDULE_GRACE_MS))
    }

    @Test
    fun `R2-L2 - two GONE uploads of one name at once - the second is skipped`() = runBlocking<Unit> {
        val c = MoveProof.Candidate(call, DriveSweepHarness.deviceUri(call), size, 1L, DriveSweepHarness.driveUri(call), size, 1L)
        var inner: Boolean? = null
        val reentrant = object : DriveCopier {
            override val where = "reentrant"
            override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome {
                if (inner == null) inner = GoneUpload.upload(context, this, c, DriveSweepHarness.driveTree) {}
                val r = DriveCopyProtocol.readCopyRequest(data)!!
                return DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(SafHelper.CopyResult.Copied(DriveSweepHarness.driveUri("new"), size), CopyTimings(), size, r.name))
            }
            override fun close() = Unit
        }
        assertTrue(GoneUpload.upload(context, reentrant, c, DriveSweepHarness.driveTree) {})
        assertEquals("the concurrent upload of the same name was skipped", false, inner)
    }
}
