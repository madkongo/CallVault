/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.DeviceFolderRescan.Listed
import com.baba.callvault.data.recordings.RenameMatcher.Gone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** C100: a missing device copy is a renamed file only when its stored fingerprint matches a new file. */
class RenameMatcherTest {

    private fun fp(hash: String, size: Long = 900L, mtime: Long = 5_000L) = FileFingerprint(size, mtime, hash)
    private fun gone(name: String, fingerprint: FileFingerprint?, size: Long? = 900L) = Gone(name, "content://dev/$name", size, 5_000L, fingerprint)
    private fun listed(name: String, size: Long = 900L, mtime: Long = 5_000L) = Listed(name, "content://dev/$name", size, mtime)

    private fun pair(gones: List<Gone>, added: List<Listed>, prints: Map<String, FileFingerprint>) =
        RenameMatcher.pair(gones, added) { prints[it.name] }

    @Test
    fun `a matching fingerprint is a rename`() {
        val result = pair(listOf(gone("a.ogg", fp("h1"))), listOf(listed("Dana.ogg")), mapOf("Dana.ogg" to fp("h1")))

        assertEquals(listOf("a.ogg" to "Dana.ogg"), result.renames.map { it.from.displayName to it.to.name })
        assertTrue(result.ambiguous.isEmpty())
    }

    @Test
    fun `the same size without a fingerprint on the old row is never a rename`() {
        val result = pair(listOf(gone("a.ogg", null)), listOf(listed("b.ogg")), mapOf("b.ogg" to fp("h1")))
        assertTrue(result.renames.isEmpty())
    }

    @Test
    fun `the same size without a fingerprint on the new file is never a rename`() {
        val result = pair(listOf(gone("a.ogg", fp("h1"))), listOf(listed("b.ogg")), emptyMap())
        assertTrue(result.renames.isEmpty())
    }

    @Test
    fun `a different fingerprint is another file, even of the same size and time`() {
        val result = pair(listOf(gone("a.ogg", fp("h1"))), listOf(listed("b.ogg")), mapOf("b.ogg" to fp("h2")))
        assertTrue(result.renames.isEmpty())
        assertTrue(result.ambiguous.isEmpty())
    }

    @Test
    fun `a modification time more than two seconds away is another file`() {
        val result = pair(
            listOf(gone("a.ogg", fp("h1", mtime = 5_000L))),
            listOf(listed("b.ogg", mtime = 9_000L)),
            mapOf("b.ogg" to fp("h1", mtime = 9_000L)),
        )
        assertTrue(result.renames.isEmpty())
    }

    @Test
    fun `another container is not a rename`() {
        val result = pair(listOf(gone("a.ogg", fp("h1"))), listOf(listed("a.m4a")), mapOf("a.m4a" to fp("h1")))
        assertTrue(result.renames.isEmpty())
    }

    @Test
    fun `two identical new files make the match ambiguous, and neither is linked`() {
        val result = pair(
            listOf(gone("a.ogg", fp("h1"))),
            listOf(listed("x.ogg"), listOf(listed("y.ogg")).single()),
            mapOf("x.ogg" to fp("h1"), "y.ogg" to fp("h1")),
        )
        assertTrue(result.renames.isEmpty())
        assertEquals(listOf("a.ogg"), result.ambiguous.map { it.displayName })
    }

    @Test
    fun `two missing identical files and one new file link to neither`() {
        val result = pair(
            listOf(gone("a.ogg", fp("h1")), gone("b.ogg", fp("h1"))),
            listOf(listed("c.ogg")),
            mapOf("c.ogg" to fp("h1")),
        )
        assertTrue(result.renames.isEmpty())
        assertEquals(setOf("a.ogg", "b.ogg"), result.ambiguous.map { it.displayName }.toSet())
    }

    @Test
    fun `two renames at once are each matched by their own bytes`() {
        val result = pair(
            listOf(gone("a.ogg", fp("h1")), gone("b.ogg", fp("h2"))),
            listOf(listed("x.ogg"), listed("y.ogg")),
            mapOf("x.ogg" to fp("h2"), "y.ogg" to fp("h1")),
        )
        assertEquals(setOf("a.ogg" to "y.ogg", "b.ogg" to "x.ogg"), result.renames.map { it.from.displayName to it.to.name }.toSet())
    }

    @Test
    fun `fingerprints are only computed for files of the right size`() {
        val asked = mutableListOf<String>()
        RenameMatcher.pair(listOf(gone("a.ogg", fp("h1"))), listOf(listed("same.ogg"), listed("other.ogg", size = 1L))) {
            asked += it.name
            null
        }
        assertEquals(listOf("same.ogg"), asked)
    }
}
