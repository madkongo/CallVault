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
import android.os.ParcelFileDescriptor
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
import com.baba.callvault.data.userdata.UserDataStore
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
import java.io.File

/**
 * G16 §4.3 (#294, M1-M3), `MoveProofTest`, `ImmediateMoveFinishTest` and `ForeignAlreadyInDriveNotMovedTest` of §7, and the
 * AfterCallPending default (brief C1). T4 row by row through [MoveProof] with the real catalog and back-off table, the copier's proof
 * reader for both PROOF_MODEs and the unseekable rule, and the sweep's and the catch-up's wiring with the `:drive` stand-in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MoveProofTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val hour = 3_600_000L
    private val day = 24 * hour
    private var now = 1_800_000_000_000L
    private val call = "20261101_100000.000+0200_out_123.ogg"
    private val size = 50_000L
    private val mtime = 1_000L
    private var callActive = false
    private var stop = false
    private var unmetered = true
    private val log = ArrayList<String>()

    /** The device side: a key per name, a re-read that may change, deletes recorded. */
    private inner class FakeDevice : MoveProof.DeviceSide {
        var reReadSize = size
        val deleted = ArrayList<Uri>()
        override fun key(uri: Uri, size: Long, mode: ProofMode) = "key"
        override fun reRead(uri: Uri) = reReadSize to mtime
        override fun delete(uri: Uri, name: String): Boolean { deleted += uri; DriveSweepHarness.files.remove(name); return true }
    }

    private class VerifyCopier(var answer: Verify = Verify.VERIFIED, var unseekable: Boolean = false, var timeOut: Boolean = false) : DriveCopier {
        val requests = ArrayList<DriveCopyProtocol.VerifyRequest>()
        val timeouts = ArrayList<Long>()
        override val where = "proof copier"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome {
            if (what != DriveCopyProtocol.MSG_VERIFY) return DriveCopyClient.Outcome.TimedOut // e.g. the MSG_STAT after a proof
            requests += DriveCopyProtocol.readVerifyRequest(data)!!
            timeouts += timeoutMs
            if (timeOut) return DriveCopyClient.Outcome.TimedOut
            return DriveCopyClient.Outcome.Reply(DriveCopyProtocol.verifyReply(answer, 128L, 5L, unseekable))
        }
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
    }

    @After
    fun tearDown() {
        AfterCallPendingSeam.binding = AfterCallPendingSeam.DEFAULT
        SyncSweepWorker.copierFactory = null
        SyncSweepWorker.proofNetworkForTest = null
        SyncSweepWorker.proofDeviceForTest = null
        DriveCatchUp.copierFactory = null
        DriveCatchUp.deviceForTest = null
        DriveCatchUp.networkForTest = null
    }

    private suspend fun catalogue(name: String = call, origin: RecordingOrigin = RecordingOrigin.RECORDED, lastModified: Long = now - 30 * day) {
        DriveSweepHarness.files[name] = size
        RecordingCatalog.recordLocal(context, name, DriveSweepHarness.deviceUri(name), size, lastModified, origin)
        RecordingCatalog.markDrive(context, name, DriveSweepHarness.driveUri(name), size, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
    }

    private fun candidate(name: String = call, seenAt: Long? = now - 25 * hour) =
        MoveProof.Candidate(name, DriveSweepHarness.deviceUri(name), size, mtime, DriveSweepHarness.driveUri(name), size, seenAt)

    private fun proof(copier: DriveCopier, mode: ProofMode = ProofMode.DOWNLOADED, elapsed: () -> Long = { 0L }) = MoveProof(
        context, copier, now = { now }, inCall = { callActive }, stopped = { stop }, journal = { log += it.render() },
        network = { DrivePresencePass.Network(validated = true, unmetered = unmetered) }, elapsed = elapsed, mode = mode, device = device,
    )

    private suspend fun row(name: String = call): RecordingEntry = RecordingDatabase.get(context).recordingDao().findByName(name)!!

    @Test
    fun `VERIFIED with a sighting over 24 h old and an unchanged re-read removes the device copy, the C50 way`() = runBlocking<Unit> {
        catalogue()
        val r = proof(VerifyCopier()).run(listOf(candidate()))
        assertEquals(1, r.moved)
        assertEquals(listOf(DriveSweepHarness.deviceUri(call)), device.deleted)
        assertNull("the local link is cleared after the delete", row().localUri)
        assertEquals(DriveSweepHarness.driveUri(call).toString(), row().driveUri)
        assertTrue(log.any { it.contains("removed: the Drive app holds an identical copy, first seen 25 h ago") })
        assertTrue("telemetry per proof (r3 L1)", log.any { it.contains("bytes_read=128 ms=5 mode=DOWNLOADED") })
    }

    @Test
    fun `a transcription asked for after the skip list was read keeps the device copy (G10-F r2 G-M3)`() = runBlocking<Unit> {
        catalogue()
        val asked = ArrayList<String>()
        // Nothing was pending at load; by the delete a tap is queued for this call.
        AfterCallPendingSeam.binding = object : AfterCallPending {
            override suspend fun names(context: Context, rows: List<RecordingEntry>, now: Long): Set<String> = emptySet()
            override suspend fun pendingNow(context: Context, name: String, now: Long): Boolean { asked += name; return true }
        }

        val r = proof(VerifyCopier()).run(listOf(candidate()))

        assertEquals("the pending state was not asked again before the delete", listOf(call), asked)
        assertEquals(0, r.moved)
        assertTrue("the device copy was deleted under a queued transcription", device.deleted.isEmpty())
        assertTrue(log.any { it.contains("a transcription still needs it; kept") })
    }

    @Test
    fun `the two-sighting rule - no sighting, or one under 24 h, is never proven or moved`() = runBlocking<Unit> {
        catalogue()
        val copier = VerifyCopier()
        proof(copier).run(listOf(candidate(seenAt = null), candidate(seenAt = now - 23 * hour)))
        assertTrue(copier.requests.isEmpty())
        assertTrue(device.deleted.isEmpty())
    }

    @Test
    fun `DIFFERENT keeps both, clears the sighting and sets no back-off - GONE clears it and asks for an upload`() = runBlocking<Unit> {
        catalogue()
        RecordingDatabase.get(context).recordingDao().setSeenEqualIfNull(listOf(call), now - 30 * hour)
        val r = proof(VerifyCopier(Verify.DIFFERENT)).run(listOf(candidate()))
        assertEquals(1, r.different)
        assertTrue(device.deleted.isEmpty())
        assertNull(row().driveSeenEqualAt)
        assertNull(RecordingDatabase.get(context).driveCheckBackoffDao().find(call, MoveProof.KIND))
        assertTrue(log.any { it.contains("differs from the device file; device copy kept") })
        val g = proof(VerifyCopier(Verify.GONE)).run(listOf(candidate()))
        assertEquals(listOf(call), g.gone.map { it.name })
        assertTrue(device.deleted.isEmpty())
    }

    @Test
    fun `UNKNOWN, unseekable and a timeout keep the copy and count towards the back-off`() = runBlocking<Unit> {
        catalogue()
        proof(VerifyCopier(Verify.UNKNOWN, unseekable = true)).run(listOf(candidate()))
        proof(VerifyCopier(timeOut = true)).run(listOf(candidate()))
        assertTrue(device.deleted.isEmpty())
        assertEquals(2, RecordingDatabase.get(context).driveCheckBackoffDao().find(call, MoveProof.KIND)!!.unknownCount)
        assertTrue(log.any { it.contains("(unseekable)") })
    }

    @Test
    fun `a re-read that changed, a call, a stop, a metered network and the budget all keep the copy`() = runBlocking<Unit> {
        catalogue()
        device.reReadSize = size + 1
        assertEquals(0, proof(VerifyCopier()).run(listOf(candidate())).moved)
        device.reReadSize = size
        callActive = true
        assertEquals("call", proof(VerifyCopier()).run(listOf(candidate())).stoppedBy)
        callActive = false
        stop = true
        assertEquals("stop", proof(VerifyCopier()).run(listOf(candidate())).stoppedBy)
        stop = false
        unmetered = false
        val metered = proof(VerifyCopier()).run(listOf(candidate()))
        assertTrue(metered.postponed)
        assertTrue(log.any { it.contains("move_proof=postponed") })
        unmetered = true
        var t = 0L
        val budget = proof(VerifyCopier(Verify.DIFFERENT), elapsed = { t.also { t += MoveProof.PROOF_BUDGET_MS / 2 } }).run(
            (1..5).map { candidate(name = "n$it.ogg") },
        )
        assertEquals("budget", budget.stoppedBy)
        assertTrue(device.deleted.isEmpty())
    }

    @Test
    fun `at most 10 proofs, oldest sighting first, and each timeout is capped at the budget left`() = runBlocking<Unit> {
        val copier = VerifyCopier(Verify.DIFFERENT)
        var t = 0L
        proof(copier, elapsed = { t }).run((1..12).map { candidate(name = "n$it.ogg", seenAt = now - (30 + it) * hour) })
        assertEquals(MoveProof.MAX_MOVE_PROOFS_PER_RUN, copier.requests.size)
        assertEquals(DriveSweepHarness.driveUri("n12.ogg"), copier.requests.first().uri)
        var calls = 0
        val late = VerifyCopier(Verify.DIFFERENT)
        // The run starts at 0; by the proof 4 min 59 s of the budget are spent.
        proof(late, mode = ProofMode.STREAMED, elapsed = { if (calls++ == 0) 0L else MoveProof.PROOF_BUDGET_MS - 1_000L }).run(listOf(candidate()))
        assertTrue("timeout ${late.timeouts}", late.timeouts.single() <= 1_000L)
    }

    @Test
    fun `the copier's reader - both PROOF_MODEs, a different size, unseekable and FileNotFound`() {
        val f = File(context.cacheDir, "proof.bin").apply { writeBytes(ByteArray(200_000) { (it % 251).toByte() }) }
        val open = { ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY) }
        val streamedKey = java.io.FileInputStream(f).use { MoveProofReader.streamedKey(it, f.length()).first }
        val whole = f.inputStream().use { MoveProofReader.wholeHash(it).first }
        val req = { mode: ProofMode, key: String, sz: Long -> DriveCopyProtocol.VerifyRequest(Uri.EMPTY, sz, key, mode) }
        MoveProofReader.statOf = { MoveProofReader.Stat(true, f.length()) }
        try {
            assertEquals(Verify.VERIFIED, MoveProofReader.classify(open, { true }, req(ProofMode.STREAMED, streamedKey, f.length())).first)
            assertEquals(Verify.VERIFIED, MoveProofReader.classify(open, { true }, req(ProofMode.DOWNLOADED, whole, f.length())).first)
            assertEquals("the whole stream was read", f.length(), MoveProofReader.classify(open, { true }, req(ProofMode.DOWNLOADED, whole, f.length())).third)
            assertEquals(Verify.DIFFERENT, MoveProofReader.classify(open, { true }, req(ProofMode.DOWNLOADED, "other", f.length())).first)
            assertEquals(Verify.DIFFERENT, MoveProofReader.classify(open, { true }, req(ProofMode.STREAMED, streamedKey, f.length() + 1)).first)
            MoveProofReader.statOf = { MoveProofReader.Stat(false, 0L) }
            val unseekable = MoveProofReader.classify(open, { true }, req(ProofMode.STREAMED, streamedKey, f.length()))
            assertEquals(Verify.UNKNOWN, unseekable.first)
            assertTrue("never DIFFERENT (M1b)", unseekable.second)
        } finally {
            MoveProofReader.statOf = { pfd -> val st = android.system.Os.fstat(pfd.fileDescriptor); MoveProofReader.Stat(android.system.OsConstants.S_ISREG(st.st_mode), st.st_size) }
        }
        val fnf = { throw java.io.FileNotFoundException("gone") }
        assertEquals(Verify.GONE, MoveProofReader.classify(fnf, { true }, req(ProofMode.STREAMED, "k", 5L)).first)
        assertEquals("offline FileNotFound is UNKNOWN", Verify.UNKNOWN, MoveProofReader.classify(fnf, { false }, req(ProofMode.STREAMED, "k", 5L)).first)
        assertEquals("the shipped mode until run 5 measures it (C6)", ProofMode.DOWNLOADED, DriveCopyProtocol.PROOF_MODE)
    }

    @Test
    fun `AfterCallPending default - a 6-day-old row is pending, an 8-day-old one is not, an unknown age is`() = runBlocking<Unit> {
        val rows = listOf(
            RecordingEntry("six.ogg", lastModified = now - 6 * day, origin = RecordingOrigin.RECORDED),
            RecordingEntry("eight.ogg", lastModified = now - 8 * day, origin = RecordingOrigin.RECORDED),
            RecordingEntry("nodate.ogg", lastModified = 0L, origin = RecordingOrigin.RECORDED),
        )
        assertEquals(setOf("six.ogg", "nodate.ogg"), AfterCallPendingSeam.DEFAULT.names(context, rows, now))
    }

    @Test
    fun `the skip list - superseded, pending repair and after-call names, and an unreadable seam skips everything`() = runBlocking<Unit> {
        val rows = listOf(RecordingEntry(call, lastModified = now - 30 * day, origin = RecordingOrigin.RECORDED))
        assertFalse(MoveSkips.load(context, rows, now).skips(call))
        AfterCallPendingSeam.binding = AfterCallPending { _, _, _ -> setOf(call) }
        assertTrue("queued transcription keeps the device copy", MoveSkips.load(context, rows, now).skips(call))
        AfterCallPendingSeam.binding = AfterCallPending { _, _, _ -> null }
        assertTrue("unknown keeps everything", MoveSkips.load(context, rows, now).skips("anything.ogg"))
    }

    @Test
    fun `sweep wiring - Drive-only, two sweeps a day apart - day 1 sets the sighting, day 2 proves and moves, foreground with 0 uploads`() = runBlocking<Unit> {
        catalogue(lastModified = System.currentTimeMillis() - 30 * day) // the sweep reads the real clock
        SyncSweepWorker.proofNetworkForTest = { DrivePresencePass.Network(true, true) }
        SyncSweepWorker.proofDeviceForTest = device
        val copier = DriveSweepHarness.Copier(drive = linkedMapOf(call to size))
        SyncSweepWorker.copierFactory = { copier }
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
        val seen = row().driveSeenEqualAt
        assertTrue("day 1: the sighting is set, nothing proven", seen != null && copier.verifies.isEmpty())
        RecordingDatabase.get(context).recordingDao().clearSeenEqual(listOf(call))
        RecordingDatabase.get(context).recordingDao().setSeenEqualIfNull(listOf(call), System.currentTimeMillis() - 25 * hour)
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
        assertEquals("day 2: one proof", listOf(call), copier.verifies)
        assertEquals("and the device copy moved", listOf(DriveSweepHarness.deviceUri(call)), device.deleted)
    }

    @Test
    fun `ForeignAlreadyInDriveNotMoved - a foreign file already in Drive keeps its device copy over two sweeps a day apart`() = runBlocking<Unit> {
        val foreign = "memo-from-another-app.ogg"
        DriveSweepHarness.files[foreign] = size
        val copier = DriveSweepHarness.Copier(drive = linkedMapOf(foreign to size))
        SyncSweepWorker.copierFactory = { copier }
        SyncSweepWorker.proofNetworkForTest = { DrivePresencePass.Network(true, true) }
        SyncSweepWorker.proofDeviceForTest = device
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
        RecordingDatabase.get(context).recordingDao().clearSeenEqual(listOf(foreign))
        RecordingDatabase.get(context).recordingDao().setSeenEqualIfNull(listOf(foreign), System.currentTimeMillis() - 25 * hour)
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
        assertTrue(foreign in DriveSweepHarness.files)
        assertTrue("never proven: never a candidate", copier.verifies.isEmpty())
        assertEquals(RecordingOrigin.DRIVE_SEEN, row(foreign).origin)
    }

    @Test
    fun `a starred row that is moved keeps its star, and retention keeps its Drive copy`() = runBlocking<Unit> {
        catalogue()
        UserDataStore.setStar(context, call, true)
        proof(VerifyCopier()).run(listOf(candidate()))
        assertNull(row().localUri)
        assertTrue(com.baba.callvault.data.transcripts.db.TranscriptDatabase.get(context).favouriteDao().isFavourite(call))
        val keep = DurableKeep.load(context, null, readBases = emptySet())
        assertTrue("DurableKeep protects the Drive copy of a starred call", keep != null && keep.protectsEntry(context, row(), row().driveUri, row().driveSizeBytes))
    }

    @Test
    fun `ImmediateMoveFinish - Immediate + Drive-only - day 1 sighting, day 2 VERIFIED removes it, metered postpones, skipped names are kept`() = runBlocking<Unit> {
        AppPreferences(context).setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        catalogue()
        catalogue(name = "recent.ogg", lastModified = now - 2 * day) // inside the after-call window: skipped
        val copier = DriveSweepHarness.Copier(drive = linkedMapOf(call to size, "recent.ogg" to size))
        DriveCatchUp.copierFactory = { copier }
        DriveCatchUp.deviceForTest = device
        DriveCatchUp.networkForTest = { DrivePresencePass.Network(true, unmetered) }
        DriveCatchUp.run(context, now, DriveCatchUp.DEFAULT_MIN_AGE_MS, false)
        assertEquals("day 1: sighting set", now, row().driveSeenEqualAt)
        assertTrue(copier.verifies.isEmpty())
        unmetered = false
        DriveCatchUp.run(context, now + 25 * hour, DriveCatchUp.DEFAULT_MIN_AGE_MS, false)
        assertTrue("metered: postponed", copier.verifies.isEmpty() && device.deleted.isEmpty())
        unmetered = true
        DriveCatchUp.run(context, now + 25 * hour, DriveCatchUp.DEFAULT_MIN_AGE_MS, false)
        assertEquals(listOf(call), copier.verifies)
        assertEquals(listOf(DriveSweepHarness.deviceUri(call)), device.deleted)
        assertTrue("recent.ogg" in DriveSweepHarness.files)
    }

    @Test
    fun `no move candidates - no listing and no copier start`() = runBlocking<Unit> {
        AppPreferences(context).setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        var started = 0
        DriveCatchUp.copierFactory = { started++; DriveSweepHarness.Copier() }
        DriveCatchUp.run(context, now, DriveCatchUp.DEFAULT_MIN_AGE_MS, false)
        assertEquals(0, started)
    }
}
