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
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.DeviceFolderRescan
import com.baba.callvault.data.recordings.OwnPublishDrain
import com.baba.callvault.data.recordings.OwnPublishLedger
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.system.storage.SafHelper.FolderListing.Entry
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PendingOwnershipSweepTest {
    @get:Rule val db = IsolatedDbRule()
    @get:Rule val work = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val folder = Uri.parse("content://synthetic.test/tree/calls")
    private val cap = 1L shl 30
    private val bytes = cap / 16
    private val old = 1_700_000_000_000L
    private val target = audio("20261128_100000.000+0200_out_123.ogg", System.currentTimeMillis() - 300_000)
    private val requests = mutableListOf<Uri>()

    private fun audio(name: String, time: Long) =
        Entry(name, Uri.parse("$folder/document/$name"), bytes, time, "audio/ogg")

    @Before
    fun prepare() {
        prefs.setRecordingFolderUri(folder)
        prefs.setDriveFolderUri(null)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setFileNameTemplate(AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE)
        prefs.setRetentionLocalDays(0)
        prefs.setRetentionDriveDays(0)
        prefs.setStorageCapBytes(cap)
        RecordingCatalog.resetDebugFaultForTest()
        assertTrue(OwnPublishLedger.read(context)!!.entries.isEmpty())
        mockkObject(SafHelper, RecordingsRepository, RecordingSidecars)
        every { SafHelper.isFolderValid(any(), folder) } returns true
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } answers {
            requests.add(secondArg<Uri>())
            true
        }
        coEvery { RecordingSidecars.deleteOrphanedFor(any(), any()) } returns 0
    }

    @After
    fun restore() {
        DebugFaults.readForTest = null
        RecordingCatalog.resetDebugFaultForTest()
        OwnPublishDrain.lookupForTest = null
        unmockkObject(SafHelper, RecordingsRepository, RecordingSidecars)
    }

    private fun listAudio(files: List<Entry>) {
        every { SafHelper.listFolder(any(), folder, any()) } returns SafHelper.FolderListing(files)
        every { SafHelper.listChildren(any(), folder) } returns DriveCopyProtocol.Listing(
            files.map { it.name }, files.map { it.uri }, files.map { bytes }, files.map { it.mtime!! },
        )
    }

    private suspend fun row(file: Entry) = RecordingDatabase.get(context).recordingDao().findByName(file.name)

    // Same writer input as RecordingForegroundService at record finish. No DAO writes in this fixture.
    private suspend fun publish(file: Entry) = RecordingCatalog.recordLocalReporting(
        context, file.name, file.uri, bytes, file.mtime!!, RecordingOrigin.RECORDED,
    )

    private suspend fun sweep(vararg expected: Uri) {
        requests.clear()
        val result = TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(expected.map { it.toString() }.sorted(), requests.map { it.toString() }.sorted())
    }

    private suspend fun pendingStar() {
        // Existing stars fill a Settings preset exactly. Only the new call could go.
        val library = (10..25).map { audio("202601${it}_100000.000+0200_out_123.ogg", old + it) }
        listAudio(library + target)
        library.forEach {
            assertNull(publish(it))
            FavouriteRepository.add(context, it.name)
        }
        assertEquals(library.map { it.name }.toSet(), FavouriteRepository.snapshot(context).toSet())
        DebugFaults.readForTest = { "g16_record_local_fail" }
        val failure = publish(target)
        DebugFaults.readForTest = null
        assertTrue(failure.toString(), failure is java.io.IOException)
        assertNull(row(target))
        val entry = OwnPublishLedger.read(context)!!.entries.single()
        assertEquals(OwnPublishLedger.hashOf(target.name), entry.nameHash)
        assertEquals(target.uri.toString(), entry.uri)
        assertEquals(DeviceFolderRescan.Result(1, 0), DeviceFolderRescan.run(context))
        assertEquals(RecordingOrigin.UNKNOWN, row(target)!!.origin)
        assertEquals(bytes, row(target)!!.localSizeBytes)
        val env = UnstarGuard.AndroidEnv(context)
        assertEquals(0, env.rules().localDays)
        assertEquals(0, env.rules().driveDays)
        assertEquals(cap, env.rules().capBytes)
        assertTrue(UnstarRisk.isSweepable(target.name, env.rules(), env.catalogue()))
        assertNull(toggle(false))
        assertTrue(target.name in FavouriteRepository.snapshot(context))
    }

    private suspend fun toggle(starred: Boolean) =
        UnstarGuard.toggle(context, RecordingsRepository.toItem(row(target)!!)!!, starred)

    private suspend fun drain() {
        OwnPublishDrain.lookupForTest = { uri ->
            check(uri == target.uri)
            OwnPublishDrain.Doc.Found(target.name, bytes, target.mtime!!)
        }
        assertEquals(OwnPublishDrain.Report(1, 0, 0, 0), OwnPublishDrain.drain(context))
        assertTrue(OwnPublishLedger.read(context)!!.entries.isEmpty())
        assertEquals(RecordingOrigin.RECORDED, row(target)!!.origin)
        assertEquals(target.uri.toString(), row(target)!!.localUri)
    }

    private suspend fun pendingCapAsk(): UnstarGuard.Ask {
        pendingStar()
        val ask = requireNotNull(toggle(true)) { "Expected a cap warning before ownership resolves" }
        assertEquals(UnstarRisk.Kind.ASK, ask.verdict.kind)
        assertTrue(ask.verdict.capApplies)
        assertEquals(0, ask.verdict.devicePeriodDays)
        assertEquals(0, ask.verdict.drivePeriodDays)
        assertTrue(target.name in FavouriteRepository.snapshot(context))
        assertEquals(RecordingOrigin.UNKNOWN, row(target)!!.origin)
        return ask
    }

    @Test fun pendingStarProtectsThroughDrainUntilConfirmation() = bounded {
        val ask = pendingCapAsk()
        drain()
        sweep()
        assertTrue(target.name in FavouriteRepository.snapshot(context))
        UnstarGuard.confirmUnstar(context, ask)
        assertFalse(target.name in FavouriteRepository.snapshot(context))
        sweep(target.uri)
    }

    @Test fun confirmingBeforeDrainStillRequiresOwnershipForEviction() = bounded {
        val ask = pendingCapAsk()
        UnstarGuard.confirmUnstar(context, ask)
        assertFalse(target.name in FavouriteRepository.snapshot(context))
        assertEquals(RecordingOrigin.UNKNOWN, row(target)!!.origin)
        sweep()
        drain()
        sweep(target.uri)
    }

    @Test fun resolvingFirstAsksAndKeepingStarPreventsEviction() = bounded {
        pendingStar()
        drain()
        val ask = requireNotNull(toggle(true))
        assertTrue(ask.verdict.capApplies)
        assertTrue(target.name in FavouriteRepository.snapshot(context))
        sweep()
        UnstarGuard.confirmUnstar(context, ask)
        assertFalse(target.name in FavouriteRepository.snapshot(context))
        sweep(target.uri)
    }

    @Test fun pendingCallWithRoomAfterDrainStaysOnDevice() = bounded {
        pendingStar()
        prefs.setStorageCapBytes(2 * cap)
        assertNull(toggle(true))
        assertFalse(target.name in FavouriteRepository.snapshot(context))
        drain()
        sweep()
    }

    private fun bounded(block: suspend () -> Unit) = runBlocking { withTimeout(90_000L) { block() } }
}
