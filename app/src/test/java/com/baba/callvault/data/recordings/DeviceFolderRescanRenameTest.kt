/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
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
    private val print = FileFingerprint(900L, 1L, "h1")

    private fun entry(name: String, size: Long?, fingerprint: FileFingerprint? = print) =
        RecordingEntry(name, localUri = "content://dev/$name", localSizeBytes = size, lastModified = 1L, fingerprint = fingerprint?.encode(), origin = RecordingOrigin.RECORDED)
    private fun listed(name: String, size: Long, mtime: Long = 1L) = Listed(name, "content://dev/$name", size, mtime)

    private fun plan(audio: List<Listed>, names: Set<String>?, catalog: List<RecordingEntry>, prints: Map<String, FileFingerprint> = emptyMap()) =
        DeviceFolderRescan.plan(StorageTarget.LOCAL, audio, names, catalog, { true }, now) { prints[it.name] }

    @Test
    fun `a file renamed in the folder is planned as a rename when the bytes match`() {
        val plan = plan(listOf(listed(renamed, 900L)), setOf(renamed), listOf(entry(old, 900L)), mapOf(renamed to print))

        assertEquals(listOf(old to renamed), plan.renames.map { it.from.displayName to it.to.name })
    }

    @Test
    fun `without a fingerprint on the old row the missing copy is only a candidate to forget`() {
        val plan = plan(listOf(listed(renamed, 900L)), setOf(renamed), listOf(entry(old, 900L, fingerprint = null)), mapOf(renamed to print))

        assertTrue(plan.renames.isEmpty())
        assertEquals(listOf("content://dev/$old"), plan.forgetCandidates)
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
            listOf(listed("x.ogg", 900L), listed("y.ogg", 900L)),
            setOf("x.ogg", "y.ogg"),
            listOf(entry(old, 900L)),
            mapOf("x.ogg" to print, "y.ogg" to print),
        )

        assertTrue(plan.renames.isEmpty())
        assertTrue("never forgotten on a guess", plan.forgetCandidates.isEmpty())
    }

    @Test
    fun `a new file that is still settling is not matched`() {
        val fresh = listed(renamed, 900L, mtime = now - 30_000L)
        val plan = plan(listOf(fresh), setOf(renamed), listOf(entry(old, 900L)), mapOf(renamed to print.copy(modifiedMs = fresh.lastModified)))

        assertTrue(plan.renames.isEmpty())
    }
}
