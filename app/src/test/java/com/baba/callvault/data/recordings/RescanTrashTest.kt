/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.db.LocalPlacement
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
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
 * #539 F3 through the real device-folder rescan: a call in the trash is never added back (a phone copy marked in place is still in
 * the folder with no catalog row), and a trashed name whose phone copy has gone into the trash folder is never parked or forgotten.
 * An unreadable trash does neither for anything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RescanTrashTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authority = "two.folders"
    private val marked = "20240101_101010.000+0200_in_0501111111.ogg"
    private val moved = "20240101_111010.000+0200_in_0502222222.ogg"
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private fun uriOf(name: String) = "content://$authority/tree/dev/document/dev%2F$name"

    private fun entry(name: String) = TrashEntry(
        displayName = name, kind = TrashKind.RECORDING, state = TrashState.MOVING, hidesName = true, trashedAt = 1L, keepDays = 30,
        localPlacement = LocalPlacement.MARKED, origLocalUri = uriOf(name), localParentUri = null, trashLocalUri = null,
        localSize = 100L, localModified = 1_000L, driveUri = null, driveSize = null, driveModified = null, sidecarUris = "",
        catalogJson = null, label = null, appKey = null, durationMs = null, bytes = 100L, lastTryAt = 0L,
    )

    @Before
    fun setUp() {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri(null)
            setStorageTarget(StorageTarget.LOCAL)
        }
        // The test provider grants no write permission, which the rescan's folder check needs.
        mockkObject(SafHelper)
        every { SafHelper.isFolderValid(any(), any()) } returns true
    }

    @After
    fun tearDown() = runBlocking {
        unmockkAll()
        listOf(marked, moved).forEach { dao.deleteByName(it) }
        TwoFoldersProvider.reset()
    }

    private fun movedCatalogued() = runBlocking {
        // A row whose phone copy is no longer in the folder (part A moved it into the trash folder, the row is not dropped yet).
        dao.upsert(RecordingEntry(moved, localUri = uriOf(moved), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
    }

    @Test
    fun `a phone copy marked in place in the trash is not added back`() = runBlocking {
        TwoFoldersProvider.files += "dev/$marked"
        TranscriptDatabase.get(context).trashDao().put(entry(marked))

        DeviceFolderRescan.run(context)

        assertNull(dao.findByName(marked))
    }

    @Test
    fun `without a trash entry the same file is added, as before`() = runBlocking {
        TwoFoldersProvider.files += "dev/$marked"

        DeviceFolderRescan.run(context)

        assertNotNull(dao.findByName(marked))
    }

    @Test
    fun `a trashed name whose phone copy left the folder is neither forgotten nor parked`() = runBlocking {
        movedCatalogued()
        TranscriptDatabase.get(context).trashDao().put(entry(moved))

        DeviceFolderRescan.run(context)

        assertNotNull("the trash drops the row itself, with no cascade and nothing parked", dao.findByName(moved))
    }

    @Test
    fun `without a trash entry the same missing copy is forgotten, as before`() = runBlocking {
        movedCatalogued()

        DeviceFolderRescan.run(context)

        assertNull(dao.findByName(moved))
    }

    @Test
    fun `an unreadable trash adds and forgets nothing`() = runBlocking {
        TwoFoldersProvider.files += "dev/$marked"
        movedCatalogued()
        mockkObject(TrashedKeys)
        coEvery { TrashedKeys.snapshotOrNull(any()) } returns null

        DeviceFolderRescan.run(context)

        assertNull(dao.findByName(marked))
        assertNotNull(dao.findByName(moved))
    }

    @Test
    fun `701 a recording forgotten because its file is gone from the folder is named by its stamp`() = runBlocking {
        movedCatalogued()
        DeviceFolderRescan.run(context)
        val said = com.baba.callvault.system.storage.DriveCopyJournal.readForReport(context).orEmpty().lines().filter { "Rescanned the device folder:" in it }
        assertTrue("$said", said.last().endsWith("1 of 1 missing forgotten (row only, data kept): stamp=20240101111010000.ogg"))
    }
}
