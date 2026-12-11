/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.recordings.DrivePresencePass
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.DriveCopyProtocol.Presence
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G16-C round 5 (rv-g16c-r3 H1, H2, L1, L2; coordinator items 1-5): evidence on demand in retention and the size cap, the proof-failure
 * notice, the cap's same-run check, proof evidence with lastModified, and the sweep's by-name branch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G16cRound5Test {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val size = 50_000L
    private val mtime = 1_700_000_000_000L
    private fun name(i: Int) = "20240101_1010%02d.000+0200_in_0501111111.ogg".format(i)
    private val call = name(0)

    /** The `:drive` copier: MSG_VERIFY answers [verify]; MSG_STAT [stat]; MSG_COPY [copy]. */
    private class Copier(var verify: Verify = Verify.VERIFIED, var stat: DriveCopyProtocol.Stat? = null,
                         var copy: ((DriveCopyProtocol.Request) -> SafHelper.CopyResult)? = null) : DriveCopier {
        var verifies = 0
        override val where = "round-5 copier"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome = when (what) {
            DriveCopyProtocol.MSG_VERIFY -> { verifies++; DriveCopyClient.Outcome.Reply(DriveCopyProtocol.verifyReply(verify, 1L, 1L)) }
            DriveCopyProtocol.MSG_STAT -> stat?.let { DriveCopyClient.Outcome.Reply(DriveCopyProtocol.statReply(it.presence, it.size, it.mtime)) } ?: DriveCopyClient.Outcome.TimedOut
            DriveCopyProtocol.MSG_COPY -> {
                val r = DriveCopyProtocol.readCopyRequest(data)!!
                DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(copy!!(r), CopyTimings(), r.sourceSize, r.name))
            }
            DriveCopyProtocol.MSG_LIST -> DriveCopyClient.Outcome.Reply(DriveCopyProtocol.listReply(DriveCopyProtocol.Listing(emptyList(), emptyList(), emptyList())))
            else -> DriveCopyClient.Outcome.Died
        }
        override fun close() = Unit
    }

    private val copier = Copier(stat = DriveCopyProtocol.Stat(Presence.PRESENT, 50_000L, 1_700_000_000_000L))

    @Before
    fun setUp() {
        workManager.start()
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        // The Drive folder lists too, so retention's untracked pass is complete and the notice is judged.
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.DRIVE_AUTHORITY)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setRetentionDriveDays(0)
        CopyProof.networkForTest = { DrivePresencePass.Network(true, true) }
        CopyProof.deviceForTest = object : MoveProof.DeviceSide {
            override fun key(uri: android.net.Uri, size: Long, mode: ProofMode) = "key"
            override fun reRead(uri: android.net.Uri) = 50_000L to 1_000L
            override fun delete(uri: android.net.Uri, name: String) = false
        }
        DriveStillThere.copierForTest = { copier }
        // The same-run check by URI asks the same copier (Robolectric has no validated network for the real path).
        DriveStillThere.statForTest = { copier.stat }
        runBlocking { RecordingCatalog.forgetUnconfirmedDriveSizesOnce(context) }
        RecordingCatalog.markDriveSizesReconfirmed(context) // a sweep re-confirmed sizes since: the notice is judged
    }

    @After
    fun tearDown() {
        CopyProof.networkForTest = null
        CopyProof.deviceForTest = null
        DriveStillThere.copierForTest = null
        DriveStillThere.statForTest = null
        SyncSweepWorker.copierFactory = null
        prefs.setRetentionLocalDays(0)
        prefs.setStorageCapBytes(0L)
    }

    /** A row from before the evidence existed: a listed Drive copy of the device size, no evidence. */
    private suspend fun preUpdateRow(n: String = call, withEvidence: Boolean = false) {
        DriveSweepHarness.files[n] = size
        val drive = DriveSweepHarness.driveUri(n).toString()
        RecordingDatabase.get(context).recordingDao().upsert(
            RecordingEntry(n, localUri = DriveSweepHarness.deviceUri(n).toString(), localSizeBytes = size, driveUri = drive, driveSizeBytes = size,
                lastModified = 1_000L, origin = RecordingOrigin.RECORDED,
                driveEvidenceUri = drive.takeIf { withEvidence }, driveEvidenceSize = size.takeIf { withEvidence },
                driveEvidenceKind = DriveEvidence.UPLOAD.takeIf { withEvidence }, driveEvidenceMtime = mtime.takeIf { withEvidence }),
        )
    }

    private fun retention() = runBlocking { TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork() }
    private fun notices() = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size

    @Test
    fun `H1 - a pre-update row in Both mode is proven in the same run, then deleted`() = runBlocking<Unit> {
        preUpdateRow()
        prefs.setRetentionLocalDays(1)
        retention()
        assertEquals(1, copier.verifies)
        assertFalse(call in DriveSweepHarness.files)
        assertEquals(0, notices())
    }

    @Test
    fun `H1 - on metered data nothing is proven, the phone copy stays, and no notice is posted`() = runBlocking<Unit> {
        preUpdateRow()
        CopyProof.networkForTest = { DrivePresencePass.Network(true, unmetered = false) }
        prefs.setRetentionLocalDays(1)
        retention()
        assertEquals(0, copier.verifies)
        assertTrue(call in DriveSweepHarness.files)
        assertEquals("merely unproven is not a failure", 0, notices())
    }

    @Test
    fun `H1 and item 2 - a proof that fails keeps the phone copy, posts the notice, backs off, and the notice stays while the call waits for its retry`() = runBlocking<Unit> {
        preUpdateRow()
        copier.verify = Verify.DIFFERENT
        prefs.setRetentionLocalDays(1)
        retention()
        assertTrue(call in DriveSweepHarness.files)
        assertEquals(1, notices())
        assertTrue(RecordingDatabase.get(context).driveCheckBackoffDao().find(call, EvidenceOnDemand.KIND) != null)
        retention() // in back-off: no new proof this run, and the call is still unconfirmed: the notice stays (lows row 112, no flicker)
        assertEquals(1, copier.verifies)
        assertEquals(1, notices())
    }

    @Test
    fun `row 112 - the notice clears once the back-off retry is verified`() = runBlocking<Unit> {
        preUpdateRow()
        copier.verify = Verify.DIFFERENT
        prefs.setRetentionLocalDays(1)
        retention()
        assertEquals(1, notices())
        val dao = RecordingDatabase.get(context).driveCheckBackoffDao()
        dao.upsert(dao.find(call, EvidenceOnDemand.KIND)!!.copy(nextAt = 0L)) // the back-off has run out
        copier.verify = Verify.VERIFIED

        retention()

        assertEquals(2, copier.verifies)
        assertFalse("proven, so the phone copy is deleted", call in DriveSweepHarness.files)
        assertEquals(0, notices())
    }

    @Test
    fun `row 112 - with no unmetered network a call waiting in back-off keeps the notice`() = runBlocking<Unit> {
        preUpdateRow()
        copier.verify = Verify.DIFFERENT
        prefs.setRetentionLocalDays(1)
        retention()
        assertEquals(1, notices())
        CopyProof.networkForTest = { DrivePresencePass.Network(true, unmetered = false) }

        retention()

        assertEquals("no new proof", 1, copier.verifies)
        assertTrue(call in DriveSweepHarness.files)
        assertEquals("the notice does not clear and come back", 1, notices())
    }

    @Test
    fun `H1 - the per-run bound - at most 20 proofs`() = runBlocking<Unit> {
        (0 until 25).forEach { preUpdateRow(name(it)) }
        copier.verify = Verify.DIFFERENT
        prefs.setRetentionLocalDays(1)
        retention()
        assertEquals(EvidenceOnDemand.MAX_PROOFS, copier.verifies)
    }

    @Test
    fun `item 5 - a lastModified change downgrades the evidence, and the next run re-proves and deletes`() = runBlocking<Unit> {
        preUpdateRow(withEvidence = true)
        copier.stat = DriveCopyProtocol.Stat(Presence.PRESENT, size, mtime + 5)
        prefs.setRetentionLocalDays(1)
        retention()
        assertTrue("this run: changed, kept", call in DriveSweepHarness.files)
        assertNull(RecordingDatabase.get(context).recordingDao().findByName(call)!!.driveEvidenceKind)
        retention()
        assertFalse("next run: proven again (with the new lastModified) and deleted", call in DriveSweepHarness.files)
    }

    @Test
    fun `H2 - the size cap's same-run check - gone, changed and unreachable each mean no delete`() = runBlocking<Unit> {
        prefs.setStorageCapBytes(1L)
        for (stat in listOf(DriveCopyProtocol.Stat(Presence.GONE, -1L, -1L), DriveCopyProtocol.Stat(Presence.PRESENT, size - 1, mtime), null)) {
            preUpdateRow(withEvidence = true)
            copier.stat = stat
            DriveStillThere.statForTest = { stat }
            copier.verify = Verify.DIFFERENT // a re-proof after a downgrade fails too
            retention()
            assertTrue("stat=$stat", call in DriveSweepHarness.files)
        }
        preUpdateRow(withEvidence = true)
        copier.stat = DriveCopyProtocol.Stat(Presence.PRESENT, size, mtime)
        DriveStillThere.statForTest = { copier.stat }
        retention()
        assertFalse("confirmed: the cap removes it", call in DriveSweepHarness.files)
    }

    @Test
    fun `L1 - a proof's evidence holds the lastModified, and the check compares it`() = runBlocking<Unit> {
        preUpdateRow()
        DriveEvidence.record(context, call, DriveSweepHarness.driveUri(call), size, DriveEvidence.UPLOAD, providerMtime = -1L)
        assertNull("an UPLOAD with no lastModified: no evidence", RecordingDatabase.get(context).recordingDao().findByName(call)!!.driveEvidenceKind)
        DriveEvidence.record(context, call, DriveSweepHarness.driveUri(call), size, DriveEvidence.PROOF, providerMtime = mtime)
        val e = RecordingDatabase.get(context).recordingDao().findByName(call)!!
        assertEquals(mtime, e.driveEvidenceMtime)
        val check = DriveStillThere(context)
        DriveStillThere.statForTest = { DriveCopyProtocol.Stat(Presence.PRESENT, size, mtime + 1) }
        assertFalse(check.confirms(e))
    }

    @Test
    fun `L2 - the sweep's already-in-Drive-by-name branch records no size and keeps the phone copy without a proof`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        DriveSweepHarness.files[call] = size
        RecordingCatalog.recordLocal(context, call, DriveSweepHarness.deviceUri(call), size, 1_000L, RecordingOrigin.RECORDED)
        SyncSweepWorker.copierFactory = { Copier(verify = Verify.DIFFERENT, copy = { SafHelper.CopyResult.AlreadyPresent(DriveSweepHarness.driveUri(it.name)) }) }
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
        assertTrue(call in DriveSweepHarness.files)
        assertNull(RecordingDatabase.get(context).recordingDao().findByName(call)!!.driveSizeBytes)
    }

    // ---- Round 5b ----

    private fun row(n: String, bytes: Long, age: Long) = RecordingEntry(
        n, localUri = DriveSweepHarness.deviceUri(n).toString(), localSizeBytes = bytes, driveUri = DriveSweepHarness.driveUri(n).toString(),
        driveSizeBytes = bytes, lastModified = age, origin = RecordingOrigin.RECORDED,
    )

    @Test
    fun `5b L1 - a passed proof with no readable lastModified is kept, flagged, and not re-proven the next night`() = runBlocking<Unit> {
        preUpdateRow()
        copier.stat = null // Drive answers no lastModified
        val first = EvidenceOnDemand(context, DriveStillThere(context), 10L)
        first.proveAll(listOf(RecordingDatabase.get(context).recordingDao().findByName(call)!!))
        val e = RecordingDatabase.get(context).recordingDao().findByName(call)!!
        assertEquals(DriveEvidence.NO_MTIME, e.driveEvidenceMtime)
        assertTrue(DriveEvidence.isStrong(e))
        val second = EvidenceOnDemand(context, DriveStillThere(context), 20L)
        second.proveAll(listOf(e))
        assertEquals("the second night proves nothing again", 1, copier.verifies)
        DriveStillThere.statForTest = { DriveCopyProtocol.Stat(Presence.PRESENT, size, -1L) }
        assertTrue("size only for that row", DriveStillThere(context).confirms(e))
        assertTrue(com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().contains("a proof passed but Drive gave no lastModified"))
    }

    @Test
    fun `5b L3 - a call over the remaining budget is skipped, smaller ones are still proven, and one larger than the budget is proven alone when first`() = runBlocking<Unit> {
        val mb = 1024L * 1024
        val rows = listOf(row(name(1), 400 * mb, 1L), row(name(2), 200 * mb, 2L), row(name(3), 50 * mb, 3L))
        EvidenceOnDemand(context, DriveStillThere(context), 10L).proveAll(rows)
        assertEquals("400 MB, then 200 MB skipped, then 50 MB", 2, copier.verifies)
        copier.verifies = 0
        val huge = listOf(row(name(4), 600 * mb, 1L), row(name(5), 10 * mb, 2L))
        EvidenceOnDemand(context, DriveStillThere(context), 10L).proveAll(huge)
        assertEquals("the oversized one alone; the budget is then spent", 1, copier.verifies)
    }
}
