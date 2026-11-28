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
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.DriveCopyProtocol.ProofMode
import com.baba.callvault.system.storage.DriveCopyProtocol.Verify
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16-D Q36 guard (brief correction 4, brief check C6): the gap tick inside the sync proof loop is observation only. A tick that
 * throws on every proof leaves the move-proof outcome exactly as without it (same moves, same deletes, same catalog), and the tick
 * is called once per proof. Through the real [MoveProof] with the real catalog and back-off table, as in MoveProofTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GapTickLeavesProofTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val hour = 3_600_000L
    private val now = 1_800_000_000_000L
    private val size = 50_000L
    private val mtime = 1_000L
    private val calls = listOf("20261101_100000.000+0200_out_123.ogg", "20261102_100000.000+0200_out_124.ogg")

    private class Device : MoveProof.DeviceSide {
        val deleted = ArrayList<Uri>()
        override fun key(uri: Uri, size: Long, mode: ProofMode) = "key"
        override fun reRead(uri: Uri) = 50_000L to 1_000L
        override fun delete(uri: Uri, name: String): Boolean { deleted += uri; DriveSweepHarness.files.remove(name); return true }
    }

    private class Copier : DriveCopier {
        override val where = "proof copier"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome =
            if (what != DriveCopyProtocol.MSG_VERIFY) DriveCopyClient.Outcome.TimedOut
            else DriveCopyClient.Outcome.Reply(DriveCopyProtocol.verifyReply(Verify.VERIFIED, 128L, 5L, false))
        override fun close() = Unit
    }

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
    }

    @After
    fun tearDown() = DriveSweepHarness.reset()

    @Test
    fun `a tick that throws on every proof changes nothing in the proofs`() = runBlocking<Unit> {
        for (name in calls) {
            DriveSweepHarness.files[name] = size
            RecordingCatalog.recordLocal(context, name, DriveSweepHarness.deviceUri(name), size, now - 30 * 24 * hour, RecordingOrigin.RECORDED)
            RecordingCatalog.markDrive(context, name, DriveSweepHarness.driveUri(name), size, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        }
        val device = Device()
        var ticks = 0
        val report = MoveProof(
            context, Copier(), now = { now }, inCall = { false }, stopped = { false }, journal = {},
            network = { DrivePresencePass.Network(validated = true, unmetered = true) }, elapsed = { 0L }, mode = ProofMode.DOWNLOADED,
            device = device, tick = { ticks++; error("the gap log broke") },
        ).run(calls.map { MoveProof.Candidate(it, DriveSweepHarness.deviceUri(it), size, mtime, DriveSweepHarness.driveUri(it), size, now - 25 * hour) })

        assertEquals("once per proof", 2, ticks)
        assertEquals(2, report.proofs)
        assertEquals(2, report.moved)
        assertNull(report.stoppedBy)
        assertEquals(calls.map { DriveSweepHarness.deviceUri(it) }, device.deleted)
        val dao = RecordingDatabase.get(context).recordingDao()
        calls.forEach { assertNull("the local link is cleared after the delete", dao.findByName(it)!!.localUri) }
    }
}
