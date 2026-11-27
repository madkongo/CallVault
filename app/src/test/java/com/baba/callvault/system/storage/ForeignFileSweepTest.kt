/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.OwnPublishLedger
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.userdata.UserDataStore
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.ui.screens.DriveRowsRules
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
 * G16 §4.2 (#343, H1, M9), `ForeignFileSweepTest` and `StarNeverChangesOriginTest` of §7, through the real [SyncSweepWorker]: a file
 * CallVault did not write is not uploaded without the switch and is counted; with the switch it is copied, and in Drive-only mode it
 * leaves the phone only after the confirmation; an UNKNOWN file is copied and never removed; a star never changes a file's origin; the
 * confirmation is pinned to the setup and a change of target clears it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForeignFileSweepTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val wm = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val own = "20261128_100000.000+0200_out_123.ogg"
    private val foreign = "voice-memo-from-other-app.ogg"
    private val unknown = "20261128_110000.000+0200_in_456.ogg"

    @Before
    fun setUp() {
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setBackupOtherAudioEnabled(false)
        OwnPublishLedger.file(context).delete()
        // Round 3 (Q36): a Drive-only delete needs a proof in the run; the harness copier answers VERIFIED.
        CopyProof.networkForTest = { com.baba.callvault.data.recordings.DrivePresencePass.Network(true, true) }
        CopyProof.deviceForTest = object : MoveProof.DeviceSide {
            override fun key(uri: android.net.Uri, size: Long, mode: DriveCopyProtocol.ProofMode) = "key"
            override fun reRead(uri: android.net.Uri) = 0L to 0L
            override fun delete(uri: android.net.Uri, name: String) = false
        }
    }

    @After
    fun tearDown() {
        SyncSweepWorker.copierFactory = null
        CopyProof.networkForTest = null
        CopyProof.deviceForTest = null
        OwnPublishLedger.file(context).delete()
    }

    private suspend fun catalogue(name: String, origin: RecordingOrigin) {
        DriveSweepHarness.files[name] = 50_000L
        RecordingCatalog.recordLocal(context, name, DriveSweepHarness.deviceUri(name), 50_000L, 1_000L, origin)
    }

    private fun sweep(copier: DriveSweepHarness.Copier): ListenableWorker.Result = runBlocking {
        SyncSweepWorker.copierFactory = { copier }
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
    }

    @Test
    fun `T5 classes`() {
        val t5 = FileOwnership.of(
            mapOf(
                "a.ogg" to RecordingOrigin.RECORDED, "b.ogg" to RecordingOrigin.LEGACY, "c.ogg" to RecordingOrigin.FOUND,
                own to RecordingOrigin.FOUND, "d.ogg" to RecordingOrigin.DRIVE_SEEN, "m.ogg" to RecordingOrigin.FOUND,
                unknown to RecordingOrigin.UNKNOWN, "i.ogg" to RecordingOrigin.IMPORTED,
            ),
            mergedNames = setOf("m.ogg"), template = "{date}", ledger = setOf(OwnPublishLedger.hashOf("ledger.ogg")),
        )
        assertEquals(Ownership.OWN, t5.classOf("a.ogg"))
        assertEquals(Ownership.OWN, t5.classOf("b.ogg"))
        assertEquals(Ownership.FOREIGN, t5.classOf("c.ogg"))
        assertEquals("an authored name is own", Ownership.OWN, t5.classOf(own))
        assertEquals(Ownership.FOREIGN, t5.classOf("d.ogg"))
        assertEquals("a merge output is own", Ownership.OWN, t5.classOf("m.ogg"))
        assertEquals("UNKNOWN wins over an authored name", Ownership.UNKNOWN, t5.classOf(unknown))
        assertEquals(Ownership.FOREIGN, t5.classOf("i.ogg"))
        assertEquals("no row: foreign this run", Ownership.FOREIGN, t5.classOf("norow.ogg"))
        assertEquals("no row but in the ledger: unknown", Ownership.UNKNOWN, t5.classOf("ledger.ogg"))
    }

    @Test
    fun `Both mode with the switch off - a foreign file is not uploaded and is counted, an own file is`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.BOTH)
        catalogue(own, RecordingOrigin.RECORDED)
        catalogue(foreign, RecordingOrigin.FOUND)
        val copier = DriveSweepHarness.Copier()
        sweep(copier)
        assertEquals(listOf(own), copier.copies)
        assertEquals(1, prefs.getForeignAudioCount())
        assertTrue("the row shows while the count is above zero", DriveRowsRules.otherAudioVisible(prefs.getForeignAudioCount(), on = false))
    }

    @Test
    fun `Drive-only with the switch on but not confirmed - the foreign file is copied and kept, the own one moves`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        catalogue(own, RecordingOrigin.RECORDED)
        catalogue(foreign, RecordingOrigin.FOUND)
        prefs.setBackupOtherAudioEnabled(true)
        val copier = DriveSweepHarness.Copier()
        sweep(copier)
        assertEquals(setOf(own, foreign), copier.copies.toSet())
        assertEquals(listOf(own), DriveSweepHarness.deleted)
        assertTrue(foreign in DriveSweepHarness.files)
        assertEquals(DriveRowsRules.OtherAudioSubtitle.DRIVE_NEEDS_CONFIRM, DriveRowsRules.otherAudioSubtitle(StorageTarget.DRIVE, on = true, confirmed = false))
    }

    @Test
    fun `Drive-only with the confirmed switch - the foreign file is copied and removed`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        catalogue(foreign, RecordingOrigin.FOUND)
        prefs.setBackupOtherAudioEnabled(true)
        prefs.setBackupOtherAudioDriveConfirmed(true)
        assertTrue(prefs.isBackupOtherAudioDriveConfirmed())
        sweep(DriveSweepHarness.Copier())
        assertEquals(listOf(foreign), DriveSweepHarness.deleted)
    }

    @Test
    fun `an UNKNOWN file is copied and never removed, even with the confirmed switch`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        catalogue(unknown, RecordingOrigin.UNKNOWN)
        prefs.setBackupOtherAudioEnabled(true)
        prefs.setBackupOtherAudioDriveConfirmed(true)
        val copier = DriveSweepHarness.Copier()
        sweep(copier)
        assertEquals(listOf(unknown), copier.copies)
        assertTrue(DriveSweepHarness.deleted.isEmpty())
    }

    @Test
    fun `the confirmation is pinned - Both then Drive clears it, a new Drive folder voids it, off drops it`() {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        prefs.setBackupOtherAudioEnabled(true)
        prefs.setBackupOtherAudioDriveConfirmed(true)
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setStorageTarget(StorageTarget.DRIVE)
        assertFalse("a switch of modes asks again", prefs.isBackupOtherAudioDriveConfirmed())
        assertTrue("the switch itself stays on", prefs.isBackupOtherAudioEnabled())
        prefs.setBackupOtherAudioDriveConfirmed(true)
        prefs.setDriveFolderUri(android.net.Uri.parse("content://${DriveSweepHarness.DRIVE_AUTHORITY}/tree/other"))
        assertFalse("pinned to the Drive folder", prefs.isBackupOtherAudioDriveConfirmed())
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        assertTrue(prefs.isBackupOtherAudioDriveConfirmed())
        prefs.setBackupOtherAudioEnabled(false)
        prefs.setBackupOtherAudioEnabled(true)
        assertFalse("turning it off drops the confirmation", prefs.isBackupOtherAudioDriveConfirmed())
        assertTrue("an on switch stays visible with no foreign file", DriveRowsRules.otherAudioVisible(0, on = true))
        assertTrue(DriveRowsRules.turnOnNeedsConfirmation(StorageTarget.DRIVE, want = true))
        assertFalse(DriveRowsRules.turnOnNeedsConfirmation(StorageTarget.BOTH, want = true))
    }

    @Test
    fun `StarNeverChangesOrigin - a starred foreign file stays FOUND, is not uploaded without the switch and never moves`() = runBlocking<Unit> {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        catalogue(foreign, RecordingOrigin.FOUND)
        UserDataStore.setStar(context, foreign, true)
        val copier = DriveSweepHarness.Copier()
        sweep(copier)
        sweep(copier)
        assertEquals(RecordingOrigin.FOUND, RecordingCatalog.findResult(context, foreign).getOrNull()!!.origin)
        assertTrue(copier.copies.isEmpty())
        assertTrue(foreign in DriveSweepHarness.files)
    }
}
