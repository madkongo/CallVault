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
import com.baba.callvault.system.interop.SidecarMarks
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G11-A r3 (review R2-M2): our own rescan rename creates a transcript `.md` under a NEW name. It is marked MAY_EXIST before the
 * rename, or a later setting-off delete for the new name would read NONE and leave the deleted text in it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SidecarRenameMarkTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authority = "two.folders"

    @Before
    fun setUp() {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri(null)
            setStorageTarget(StorageTarget.LOCAL)
        }
        context.getSharedPreferences("sidecar_marks", Context.MODE_PRIVATE).edit().clear().commit()
    }

    /**
     * The rescan test catalogues what it lists into the process-wide recordings database, which outlives this class in the JVM. Left
     * there, those rows showed up in OriginalRepairWiringTest's library when the two shared a test fork (found on rf/g06b2, BabApps
     * #436). Every name these tests can catalogue is removed again.
     */
    @After
    fun tearDown() = runBlocking {
        val dao = com.baba.callvault.data.recordings.db.RecordingDatabase.get(context).recordingDao()
        CATALOGUED_HERE.forEach { dao.deleteByName(it) }
        TwoFoldersProvider.reset()
    }

    private companion object {
        val CATALOGUED_HERE = listOf(
            "20240101_101010.000+0200_in_0501111111.ogg", "copied-by-hand.md", "restored-later.md",
            "new_20261127.ogg", "old_20261127.ogg", "new_20261127.md", "old_20261127.md",
            "orig_20261127.ogg", "fixed_20261127.ogg", "orig_20261127.md", "fixed_20261127.md",
        )
    }

    @Test
    fun `a rescan rename marks the new md before it exists`() = runBlocking {
        TwoFoldersProvider.files += listOf("dev/new_20261127.ogg")
        assertTrue(SidecarMarks.settle(context)) // settled: nothing there, every name NONE
        assertEquals(SidecarMarks.Mark.NONE, SidecarMarks.markOf(context, "new_20261127.md"))
        TwoFoldersProvider.files += "dev/old_20261127.md"

        RecordingSidecars.renameFor(context, "old_20261127.ogg", "new_20261127.ogg")

        assertTrue("the sidecar moved", TwoFoldersProvider.files.contains("dev/new_20261127.md"))
        assertEquals(SidecarMarks.Mark.MAY_EXIST, SidecarMarks.markOf(context, "new_20261127.md"))
    }

    @Test
    fun `the repair copy marks the new md before it puts it`() = runBlocking {
        assertTrue(SidecarMarks.settle(context))
        val dev = "content://$authority/tree/dev".toUri()
        val put = ArrayList<String>()
        val io = object : com.baba.callvault.data.userdata.SidecarFolderIo {
            override fun list(folder: android.net.Uri) = com.baba.callvault.system.storage.DriveCopyProtocol.Listing(
                listOf("orig_20261127.md"), listOf("content://$authority/tree/dev/document/dev%2Forig_20261127.md".toUri()), listOf(10L),
            )
            override fun read(uri: android.net.Uri): String = "text"
            override fun delete(uri: android.net.Uri): Boolean = false
            override fun rename(uri: android.net.Uri, newName: String): Boolean = false
            override fun put(folder: android.net.Uri, name: String, existing: android.net.Uri?, text: String): android.net.Uri {
                // The mark must already be there when the file is created.
                assertEquals(SidecarMarks.Mark.MAY_EXIST, SidecarMarks.markOf(context, name))
                put += name
                return "$folder/$name".toUri()
            }
        }
        assertTrue(RecordingSidecars.copyFor(context, "orig_20261127.ogg", "fixed_20261127.ogg", io))
        assertEquals(listOf("fixed_20261127.md"), put)
        assertEquals(dev, AppPreferences(context).getRecordingFolderUri())
    }

    @Test
    fun `the rescan marks every md in its listing`() = runBlocking {
        TwoFoldersProvider.files += listOf("dev/20240101_101010.000+0200_in_0501111111.ogg", "dev/copied-by-hand.md")
        assertTrue(SidecarMarks.settle(context))
        TwoFoldersProvider.files += "dev/restored-later.md" // arrives after the check settled the folder
        assertEquals(SidecarMarks.Mark.NONE, SidecarMarks.markOf(context, "restored-later.md"))

        // The test provider grants no write permission, which the rescan's folder check needs.
        io.mockk.mockkObject(com.baba.callvault.system.storage.SafHelper)
        try {
            io.mockk.every { com.baba.callvault.system.storage.SafHelper.isFolderValid(any(), any()) } returns true
            DeviceFolderRescan.run(context)
        } finally {
            io.mockk.unmockkObject(com.baba.callvault.system.storage.SafHelper)
        }

        assertEquals(SidecarMarks.Mark.MAY_EXIST, SidecarMarks.markOf(context, "restored-later.md"))
    }
}
