/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.DeviceFolderRescan.Listed
import com.baba.callvault.data.recordings.db.RecordingEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** C100: the rescan's plan tells a renamed file from a deleted one before anything is forgotten. */
class DeviceFolderRescanRenameTest {

    private val old = "20261106_101010.123+0200_in_0501234567.ogg"
    private val renamed = "Dana.ogg"
    private val now = 10_000_000L

    private fun entry(name: String, size: Long?) = RecordingEntry(name, localUri = "content://dev/$name", localSizeBytes = size, lastModified = 1L)
    private fun listed(name: String, size: Long) = Listed(name, "content://dev/$name", size, 1L)

    private fun plan(audio: List<Listed>, names: Set<String>?, catalog: List<RecordingEntry>) =
        DeviceFolderRescan.plan(StorageTarget.LOCAL, audio, names, catalog, { true }, now)

    @Test
    fun `a file renamed in the folder is planned as a rename, not an add plus a forget`() {
        val plan = plan(listOf(listed(renamed, 900L)), setOf(renamed), listOf(entry(old, 900L)))

        assertEquals(listOf(old to renamed), plan.renames.map { it.from.displayName to it.to.name })
    }

    @Test
    fun `a file deleted by hand is still only a candidate to forget`() {
        val plan = plan(emptyList(), setOf("other.ogg"), listOf(entry(old, 900L)))

        assertTrue(plan.renames.isEmpty())
        assertEquals(listOf("content://dev/$old"), plan.forgetCandidates)
    }

    @Test
    fun `an ambiguous match is kept out of the forget list`() {
        val plan = plan(
            listOf(listed("x.ogg", 900L)),
            setOf("x.ogg"),
            listOf(entry("a.ogg", 900L), entry("b.ogg", 900L)),
        )

        assertTrue(plan.renames.isEmpty())
        assertTrue("never forgotten on a guess", plan.forgetCandidates.isEmpty())
    }
}
