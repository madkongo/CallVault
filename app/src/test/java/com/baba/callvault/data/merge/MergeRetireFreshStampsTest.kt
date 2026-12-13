/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.TwoFoldersProvider
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * BabApps #582, round 4: a merge retires each input with the row as it is NOW (a Drive copy stamped since the join began goes too), and an
 * input whose copy the folder refused is not hidden: its row stays, so nothing is lost to the library while a file is still on disk.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MergeRetireFreshStampsTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authority = "retire.fresh"
    private val part = "20240101_101010.000+0200_in_0501111111.ogg"
    private val dao get() = RecordingDatabase.get(context).recordingDao()

    private fun uri(root: String, name: String): Uri = "content://$authority/tree/$root/document/$root%2F$name".toUri()

    @Before
    fun setUp(): Unit = runBlocking {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri("content://$authority/tree/drive".toUri())
        }
        TwoFoldersProvider.files += listOf("dev/$part", "drive/$part")
    }

    @After
    fun tearDown(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        TwoFoldersProvider.reset()
    }

    private fun local() = RecordingEntry(part, localUri = uri("dev", part).toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED)

    @Test
    fun `a Drive copy stamped after the merge read its inputs is deleted with the phone copy`() = runBlocking {
        val snapshot = local() // what the merge read minutes ago: no Drive copy yet
        dao.upsert(snapshot.copy(driveUri = uri("drive", part).toString(), driveSizeBytes = 100L)) // an upload stamped it meanwhile

        val retired = MergeService.retireMergedInput(context, snapshot.displayName, wasMerge = false)

        assertTrue(retired)
        assertFalse("the phone copy went", "dev/$part" in TwoFoldersProvider.files)
        assertFalse("and the Drive copy the merge never saw in its snapshot", "drive/$part" in TwoFoldersProvider.files)
        assertNull(dao.findByName(part))
    }

    @Test
    fun `an input whose phone copy the folder refuses keeps its row and is not hidden`() = runBlocking {
        dao.upsert(local())
        TwoFoldersProvider.refuse += "dev/$part"

        val retired = MergeService.retireMergedInput(context, part, wasMerge = false)

        assertFalse(retired)
        assertTrue("the file is still on disk", "dev/$part" in TwoFoldersProvider.files)
        assertNotNull("so its row stays: the person still sees the call", dao.findByName(part))
    }

    @Test
    fun `an input with no copy refused is retired and its row removed`() = runBlocking {
        dao.upsert(local())

        val retired = MergeService.retireMergedInput(context, part, wasMerge = false)

        assertTrue(retired)
        assertNull(dao.findByName(part))
        assertEquals(emptyList<String>(), TwoFoldersProvider.files.filter { it.startsWith("dev/") })
    }

    @Test
    fun `a phone copy that is already gone is retired, not reported as one the folder refused`() = runBlocking {
        TwoFoldersProvider.files -= "dev/$part"
        TwoFoldersProvider.refuse += "dev/$part" // would read as "refused" if it were asked to delete
        dao.upsert(local())

        val retired = MergeService.retireMergedInput(context, part, wasMerge = false)

        assertTrue(retired)
        assertNull(dao.findByName(part))
    }
}
