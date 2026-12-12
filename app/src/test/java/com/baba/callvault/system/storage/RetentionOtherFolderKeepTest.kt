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
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.data.userdata.UserBlock
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2.5.2 item 7, row 27 (BabApps #528, R4-L1): in Both mode a star that sits only in the OTHER folder's sidecar protects a
 * copy in this one. A folder whose marks cannot be read protects it too (unknown means keep), and says so in the always-on log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetentionOtherFolderKeepTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val deviceFolder = "content://fake.docs/tree/primary%3ARec"
    private val driveFolder = "content://fake.drive/tree/Rec"
    private lateinit var io: FakeSidecarFolderIo
    private val deleted = mutableListOf<String>()

    private val plain = "20240101_101010.000+0200_in_0501111111.ogg"
    private val driveStarred = "20240103_101010.000+0200_in_0503333333.ogg"
    private val deviceStarred = "20240104_101010.000+0200_in_0504444444.ogg"
    private val all = listOf(plain, driveStarred, deviceStarred)

    private fun sidecar(name: String) = name.substringBeforeLast('.') + ".json"
    private val starBlock = UserBlockFormat.write(null, UserBlock(null, true, emptyList(), 1, 0L))

    @Before
    fun setUp(): Unit = runBlocking {
        io = FakeSidecarFolderIo()
        DurableKeep.ioFactory = { io }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        com.baba.callvault.data.recordings.RecordingCatalog.forgetUnconfirmedDriveSizesOnce(context)
        prefs.setRecordingFolderUri(Uri.parse(deviceFolder))
        prefs.setDriveFolderUri(Uri.parse(driveFolder))
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setFileNameTemplate(AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE)
        prefs.setRetentionDriveDays(0)
        prefs.setRetentionLocalDays(7)
        prefs.setStorageCapBytes(0L)
        all.forEach { n ->
            dao.upsert(
                RecordingEntry(
                    n, localUri = "$deviceFolder/document/$n", driveUri = "$driveFolder/document/$n",
                    localSizeBytes = 500L, driveSizeBytes = 500L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED,
                    driveEvidenceUri = "$driveFolder/document/$n", driveEvidenceSize = 500L,
                    driveEvidenceKind = DriveEvidence.UPLOAD, driveEvidenceMtime = 77L,
                ),
            )
            io.put(deviceFolder, n, "audio")
            io.put(driveFolder, n, "audio")
        }
        io.put(driveFolder, sidecar(driveStarred), starBlock)
        io.put(deviceFolder, sidecar(deviceStarred), starBlock)
        DriveStillThere.statForTest = { DriveCopyProtocol.Stat(DriveCopyProtocol.Presence.PRESENT, 500L, 77L) }
        mockkObject(RecordingsRepository)
        mockkObject(RecordingSidecars)
        coEvery { RecordingsRepository.deleteCopy(any(), any(), any()) } answers {
            deleted += secondArg<Uri>().toString(); true
        }
        coEvery { RecordingSidecars.deleteOrphanedFor(any(), any()) } returns 0
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        DriveStillThere.statForTest = null
        DurableKeep.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        prefs.setRetentionLocalDays(0)
        prefs.setRetentionDriveDays(0)
        prefs.setStorageCapBytes(0L)
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setDriveFolderUri(null)
    }

    private fun sweep() = runBlocking { TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork() }
    private fun log() = UsbDebuggingEvents.readForReport(context).orEmpty()
    private fun device(name: String) = "$deviceFolder/document/$name"
    private fun drive(name: String) = "$driveFolder/document/$name"

    @Test
    fun `a star only in the Drive sidecar keeps the device copy`() {
        sweep()

        assertEquals("only the unstarred call's device copy goes", listOf(device(plain)), deleted)
        assertTrue(log(), log().contains("kept 1 cop"))
    }

    @Test
    fun `a star only in the device sidecar keeps the Drive copy by age`() {
        prefs.setRetentionLocalDays(0)
        prefs.setRetentionDriveDays(7)

        sweep()

        assertEquals("the call starred only on the phone keeps its Drive copy; the Drive-starred one is its own folder's mark", setOf(drive(plain)), deleted.toSet())
    }

    @Test
    fun `the size cap keeps a device copy starred only in the Drive sidecar`() {
        prefs.setRetentionLocalDays(0)
        prefs.setStorageCapBytes(1L)

        sweep()

        assertEquals(listOf(device(plain)), deleted)
    }

    @Test
    fun `a Drive folder whose marks cannot be listed keeps every device copy and logs it`() {
        io.failFolders += driveFolder

        sweep()

        assertEquals(emptyList<String>(), deleted)
        assertTrue(log(), log().contains("marks could not be read"))
    }

    @Test
    fun `no star anywhere deletes as before`() {
        io.folders[driveFolder]!!.remove(sidecar(driveStarred))
        io.folders[deviceFolder]!!.remove(sidecar(deviceStarred))

        sweep()

        assertEquals(setOf(device(plain), device(driveStarred), device(deviceStarred)), deleted.toSet())
    }

    @Test
    fun `a Drive sidecar that cannot be read keeps the device copy`() {
        io.folders[driveFolder]!![sidecar(plain)] = null

        sweep()

        assertTrue(device(plain) !in deleted)
    }
}
