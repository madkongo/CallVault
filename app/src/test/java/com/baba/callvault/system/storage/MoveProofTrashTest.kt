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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.DrivePresencePass
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.system.storage.DriveCopyProtocol.ProofMode
import com.baba.callvault.system.storage.DriveCopyProtocol.Verify
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
 * #539 review H2: the Drive-only move's proof (MoveProof) and the re-upload of a gone Drive copy (GoneUpload) go through the trash
 * gate. A call in the trash (or a trash that cannot be read) never gets a catalog row back and never loses its phone copy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MoveProofTrashTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val hour = 3_600_000L
    private val now = 1_800_000_000_000L
    private val call = "20261101_100000.000+0200_out_123.ogg"
    private val size = 50_000L
    private val mtime = 1_000L

    private inner class FakeDevice : MoveProof.DeviceSide {
        val deleted = ArrayList<Uri>()
        override fun key(uri: Uri, size: Long, mode: ProofMode) = "key"
        override fun reRead(uri: Uri) = size to mtime
        override fun delete(uri: Uri, name: String): Boolean { deleted += uri; return true }
    }

    private object Verifier : DriveCopier {
        override val where = "proof copier"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome {
            if (what != DriveCopyProtocol.MSG_VERIFY) return DriveCopyClient.Outcome.TimedOut
            return DriveCopyClient.Outcome.Reply(DriveCopyProtocol.verifyReply(Verify.VERIFIED, 128L, 5L, false))
        }
        override fun close() = Unit
    }

    private val uploaded = DriveSweepHarness.driveUri("new-upload")

    private val uploader = object : DriveCopier {
        override val where = "uploader"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long) = DriveCopyClient.Outcome.Reply(
            DriveCopyProtocol.copyReply(SafHelper.CopyResult.Copied(uploaded, size), CopyTimings(), size, call),
        )
        override fun close() = Unit
    }

    private val device = FakeDevice()

    @Before
    fun setUp() {
        workManager.start()
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        AppPreferences(context).apply {
            setRecordingFolderUri(DriveSweepHarness.sourceTree)
            setDriveFolderUri(DriveSweepHarness.driveTree)
            setStorageTarget(StorageTarget.DRIVE)
        }
        AfterCallPendingSeam.binding = AfterCallPendingSeam.DEFAULT
        mockkObject(TrashedKeys)
    }

    @After
    fun tearDown() {
        unmockkObject(TrashedKeys)
    }

    private fun candidate() = MoveProof.Candidate(call, DriveSweepHarness.deviceUri(call), size, mtime, DriveSweepHarness.driveUri(call), size, now - 25 * hour)

    private fun proof() = MoveProof(
        context, Verifier, now = { now }, inCall = { false }, stopped = { false }, journal = {},
        network = { DrivePresencePass.Network(validated = true, unmetered = true) }, elapsed = { 0L }, mode = ProofMode.DOWNLOADED, device = device,
    )

    private suspend fun row() = RecordingDatabase.get(context).recordingDao().findByName(call)

    private fun trashSays(snapshot: TrashedKeys.Snapshot?) {
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns snapshot
    }

    @Test
    fun `a proven move of a call in the trash re-creates no row and keeps its phone copy`() = runBlocking<Unit> {
        trashSays(TrashedKeys.Snapshot(setOf(call), emptySet()))
        proof().run(listOf(candidate()))
        assertTrue("the phone copy of a trashed call was deleted", device.deleted.isEmpty())
        assertNull("a trashed call was put back in the library", row())
    }

    @Test
    fun `a proven move whose phone document is in the trash keeps it`() = runBlocking<Unit> {
        trashSays(TrashedKeys.Snapshot(emptySet(), setOf(RecordingDeleter.keyOf(DriveSweepHarness.deviceUri(call)))))
        proof().run(listOf(candidate()))
        assertTrue(device.deleted.isEmpty())
        assertNull(row())
    }

    @Test
    fun `a proven move with the trash unreadable does nothing this run`() = runBlocking<Unit> {
        trashSays(null)
        proof().run(listOf(candidate()))
        assertTrue(device.deleted.isEmpty())
        assertNull(row())
    }

    @Test
    fun `a proven move of a call not in the trash still finishes`() = runBlocking<Unit> {
        trashSays(TrashedKeys.Snapshot.EMPTY)
        RecordingCatalog.recordLocal(context, call, DriveSweepHarness.deviceUri(call), size, mtime, RecordingOrigin.RECORDED)
        proof().run(listOf(candidate()))
        assertEquals(listOf(DriveSweepHarness.deviceUri(call)), device.deleted)
        assertEquals(DriveSweepHarness.driveUri(call).toString(), row()?.driveUri)
    }

    @Test
    fun `a gone copy re-uploaded for a call in the trash is not stamped back into the library`() = runBlocking<Unit> {
        trashSays(TrashedKeys.Snapshot(setOf(call), emptySet()))
        GoneUpload.upload(context, uploader, candidate(), DriveSweepHarness.driveTree) {}
        assertNull("a trashed call was put back in the library", row())
    }

    @Test
    fun `a gone copy re-uploaded with the trash unreadable is uploaded but not stamped`() = runBlocking<Unit> {
        trashSays(null)
        GoneUpload.upload(context, uploader, candidate(), DriveSweepHarness.driveTree) {}
        assertNull(row())
    }
}
