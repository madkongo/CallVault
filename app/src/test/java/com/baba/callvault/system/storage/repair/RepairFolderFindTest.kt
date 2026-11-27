/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.TwoFoldersProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-E LOW (G02-E2 brief): the crash-window lookup of a repair publish ([RepairFolder.findDocument]) asks the provider directly, as
 * DocumentProbe does. A provider error is UNKNOWN (a throw, so the publish answers Retry), never "no child" and never a 0-byte
 * document that the resume would take for its own empty create and delete.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RepairFolderFindTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val authority = "repair.find"
    private val folder = "content://$authority/tree/dev".toUri()
    private val name = "call (repaired).m4a"

    @Before
    fun setUp() {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
    }

    @Test
    fun `a document that is there is found with its provider size and mtime`() {
        TwoFoldersProvider.files += "dev/$name"
        val found = RepairFolder.findDocument(context, folder, name)
        assertEquals(100L, found?.size)
        assertEquals(1_000L, found?.modifiedMs)
    }

    @Test
    fun `no document of that name is null`() {
        TwoFoldersProvider.files += "dev/other.m4a"
        assertNull(RepairFolder.findDocument(context, folder, name))
    }

    @Test
    fun `a provider error on the found document is UNKNOWN, never a 0-byte document`() {
        TwoFoldersProvider.files += "dev/$name"
        TwoFoldersProvider.failQuery += "dev/$name"
        val r = runCatching { RepairFolder.findDocument(context, folder, name) }
        assertTrue("a provider error must throw (UNKNOWN), got ${r.getOrNull()}", r.isFailure)
    }

    @Test
    fun `a document answer flagged with the provider's error is UNKNOWN`() {
        TwoFoldersProvider.files += "dev/$name"
        TwoFoldersProvider.errorEmpty += "dev/$name"
        val r = runCatching { RepairFolder.findDocument(context, folder, name) }
        assertTrue("an error-flagged answer must throw (UNKNOWN), got ${r.getOrNull()}", r.isFailure)
    }

    @Test
    fun `one publish lists the folder once for all its candidate names, and still asks each found document directly`() {
        TwoFoldersProvider.files += listOf("dev/$name", "dev/call (repaired) (1).m4a")
        val lookup = RepairFolder.FolderLookup(context, folder)
        val before = TwoFoldersProvider.childrenQueries
        assertEquals(100L, lookup.find(name)?.size)
        assertEquals(100L, lookup.find("call (repaired) (1).m4a")?.size)
        assertNull(lookup.find("call (repaired) (2).m4a"))
        assertEquals(1, TwoFoldersProvider.childrenQueries - before)
        TwoFoldersProvider.failQuery += "dev/$name"
        assertTrue("the found document is still asked directly", runCatching { lookup.find(name) }.isFailure)
    }
}
