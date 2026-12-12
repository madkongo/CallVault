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
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R44 (BabApps #381, 2.5.2 item 7 batch B2): the sweep reads the device folder in ONE listing (name, size, time and type from one
 * cursor), not `listFiles()` plus about four provider calls per file. The decisions are the ones the per-file reads gave; a listing that
 * cannot be read stops the sweep (never "an empty folder"); an entry with no size falls back to the old per-file call for that file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncSweepListingTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val wm = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val a = "20261128_100000.000+0200_out_111.ogg"
    private val b = "20261128_110000.000+0200_in_222.ogg"
    private val c = "20261128_120000.000+0200_in_333.ogg"
    private val onDrive = "20261128_090000.000+0200_in_444.ogg"
    private val empty = "20261128_080000.000+0200_in_555.ogg"
    private val folder = "20261128_070000.000+0200_in_666"

    @Before
    fun setUp() {
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setStorageTarget(StorageTarget.BOTH)
        OwnPublishLedger.file(context).delete()
        runBlocking {
            listOf(a, b, c, onDrive).forEach { n ->
                DriveSweepHarness.files[n] = 50_000L
                RecordingCatalog.recordLocal(context, n, DriveSweepHarness.deviceUri(n), 50_000L, 1_000L, RecordingOrigin.RECORDED)
            }
        }
        DriveSweepHarness.files[empty] = 0L // capture never ran: never copied
        DriveSweepHarness.files[folder] = 4096L
        DriveSweepHarness.dirNames += folder // a directory in the folder: not a recording
    }

    @After
    fun tearDown() {
        SyncSweepWorker.copierFactory = null
        OwnPublishLedger.file(context).delete()
    }

    private fun sweep(copier: DriveSweepHarness.Copier): ListenableWorker.Result = runBlocking {
        SyncSweepWorker.copierFactory = { copier }
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
    }

    private fun journal() = DriveCopyJournal.readForReport(context).orEmpty()

    @Test
    fun `one listing, the same decisions as the per-file reads, no per-file provider call`() {
        val copier = DriveSweepHarness.Copier(drive = linkedMapOf(onDrive to 50_000L))

        val result = sweep(copier)

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals("copies exactly the recordings that are neither in Drive, empty nor a directory", setOf(a, b, c), copier.copies.toSet())
        assertEquals("one listing of the device folder for the whole sweep", 1, DriveSweepHarness.childrenQueries.get())
        assertEquals("no per-file document query (type, size, time)", 0, DriveSweepHarness.documentQueries.get())
    }

    @Test
    fun `a folder that cannot be listed stops the sweep, deletes nothing and logs the reason`() {
        prefs.setStorageTarget(StorageTarget.DRIVE) // the mode that deletes device copies
        DriveSweepHarness.failChildren = true
        val copier = DriveSweepHarness.Copier()

        sweep(copier)

        assertEquals(emptyList<String>(), copier.copies)
        assertEquals(emptyList<String>(), DriveSweepHarness.deleted)
        assertTrue(journal(), journal().contains("could not be listed"))
    }

    @Test
    fun `an entry with no size is read on its own, as before, and nothing else is`() {
        DriveSweepHarness.nullSizeNames += b
        val copier = DriveSweepHarness.Copier()

        sweep(copier)

        assertEquals(setOf(a, b, c, onDrive), copier.copies.toSet())
        assertTrue("the fallback asked the provider about that file", DriveSweepHarness.documentQueries.get() > 0)
        assertEquals(1, DriveSweepHarness.childrenQueries.get())
        assertTrue(journal(), journal().contains("1 file(s) came with no size or time"))
    }

    @Test
    fun `Drive-only still moves a verified copy off the phone`() {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        CopyProof.networkForTest = { com.baba.callvault.data.recordings.DrivePresencePass.Network(true, true) }
        CopyProof.deviceForTest = object : MoveProof.DeviceSide {
            override fun key(uri: android.net.Uri, size: Long, mode: DriveCopyProtocol.ProofMode) = "key"
            override fun reRead(uri: android.net.Uri) = 0L to 0L
            override fun delete(uri: android.net.Uri, name: String) = false
        }
        try {
            sweep(DriveSweepHarness.Copier())
        } finally {
            CopyProof.networkForTest = null
            CopyProof.deviceForTest = null
        }

        assertEquals(setOf(a, b, c, onDrive), DriveSweepHarness.deleted.toSet())
        assertTrue("the directory and the empty file stay", folder in DriveSweepHarness.files && empty in DriveSweepHarness.files)
    }

    @Test
    fun `a file that grew after the listing is kept on the phone and the others still move`() {
        prefs.setStorageTarget(StorageTarget.DRIVE)
        CopyProof.networkForTest = { com.baba.callvault.data.recordings.DrivePresencePass.Network(true, true) }
        CopyProof.deviceForTest = object : MoveProof.DeviceSide {
            override fun key(uri: android.net.Uri, size: Long, mode: DriveCopyProtocol.ProofMode) = "key"
            override fun reRead(uri: android.net.Uri) = 0L to 0L
            override fun delete(uri: android.net.Uri, name: String) = false
        }
        try {
            // The proof of `a` is answered while the file is being written to: its length is no longer the one the listing gave.
            sweep(DriveSweepHarness.Copier(verify = { name -> if (name == a) DriveSweepHarness.files[a] = 60_000L; DriveCopyProtocol.Verify.VERIFIED }))
        } finally {
            CopyProof.networkForTest = null
            CopyProof.deviceForTest = null
        }

        assertEquals(setOf(b, c, onDrive), DriveSweepHarness.deleted.toSet())
        assertTrue("the grown file is still on the phone", a in DriveSweepHarness.files)
        assertTrue(journal(), journal().contains("it is not the file the sweep listed"))
    }
}
