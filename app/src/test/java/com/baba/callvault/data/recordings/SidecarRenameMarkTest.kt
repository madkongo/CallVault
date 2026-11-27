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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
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
}
