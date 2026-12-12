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
 * #247 (BabApps #431): when a call is re-linked after being renamed outside the app, its `.json` follows the new name. A provider
 * that cannot rename answers null (it does not throw), which used to be counted as a rename that never happened.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RenameSidecarFailureTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authority = "rename.sidecars"
    private val from = "20240101_101010.000+0200_in_0501111111.ogg"
    private val to = "renamed-call.ogg"

    @Before
    fun setUp() {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri(null)
        }
        TwoFoldersProvider.files += listOf("dev/$to", "dev/${from.substringBeforeLast('.')}.json")
    }

    @Test
    fun `the json follows the renamed audio`() = runBlocking {
        val renamed = RecordingSidecars.renameFor(context, from, to)

        assertEquals(1, renamed)
        assertTrue("dev/${to.substringBeforeLast('.')}.json" in TwoFoldersProvider.files)
        assertTrue("dev/${from.substringBeforeLast('.')}.json" !in TwoFoldersProvider.files)
    }

    @Test
    fun `a provider that refuses the rename is not counted as having renamed it`() = runBlocking {
        TwoFoldersProvider.refuseRename += "dev/${from.substringBeforeLast('.')}.json"

        val renamed = RecordingSidecars.renameFor(context, from, to)

        assertEquals(0, renamed)
        assertTrue("the old json stays where it is, and still protects the file by its key", "dev/${from.substringBeforeLast('.')}.json" in TwoFoldersProvider.files)
    }
}
