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

/** C100: which missing device copy is really a file that was renamed in the folder. */
class RenameMatcherTest {

    private fun gone(name: String, size: Long?, mtime: Long = 5L) = Gone(name, "content://dev/$name", size, mtime)
    private fun listed(name: String, size: Long, mtime: Long = 5L) = Listed(name, "content://dev/$name", size, mtime)

    @Test
    fun `a missing file and a new file of the same size are one renamed file`() {
        val result = RenameMatcher.pair(
            listOf(gone("20261106_101010_in_0501.ogg", 900L)),
            listOf(listed("Dana call.ogg", 900L)),
        )

        assertEquals(listOf("20261106_101010_in_0501.ogg" to "Dana call.ogg"), result.renames.map { it.from.displayName to it.to.name })
        assertTrue(result.ambiguous.isEmpty())
    }

    @Test
    fun `a different size is not a rename`() {
        val result = RenameMatcher.pair(listOf(gone("a.ogg", 900L)), listOf(listed("b.ogg", 901L)))

        assertTrue(result.renames.isEmpty())
        assertTrue("a genuine delete stays a delete", result.ambiguous.isEmpty())
    }

    @Test
    fun `an unknown size never pairs`() {
        assertTrue(RenameMatcher.pair(listOf(gone("a.ogg", null)), listOf(listed("b.ogg", 0L))).renames.isEmpty())
        assertTrue(RenameMatcher.pair(listOf(gone("a.ogg", 0L)), listOf(listed("b.ogg", 0L))).renames.isEmpty())
    }

    @Test
    fun `another container is not a rename`() {
        assertTrue(RenameMatcher.pair(listOf(gone("a.ogg", 900L)), listOf(listed("a.m4a", 900L))).renames.isEmpty())
    }

    @Test
    fun `two missing files of one size and one new file pair with neither`() {
        val result = RenameMatcher.pair(
            listOf(gone("a.ogg", 900L, mtime = 5L), gone("b.ogg", 900L, mtime = 5L)),
            listOf(listed("c.ogg", 900L, mtime = 5L)),
        )

        assertTrue("it would put one call's notes on another", result.renames.isEmpty())
        assertEquals("and neither is forgotten", setOf("a.ogg", "b.ogg"), result.ambiguous.map { it.displayName }.toSet())
    }

    @Test
    fun `two same-size pairs are told apart by the modification time`() {
        val result = RenameMatcher.pair(
            listOf(gone("a.ogg", 900L, mtime = 1L), gone("b.ogg", 900L, mtime = 2L)),
            listOf(listed("x.ogg", 900L, mtime = 2L), listed("y.ogg", 900L, mtime = 1L)),
        )

        assertEquals(setOf("a.ogg" to "y.ogg", "b.ogg" to "x.ogg"), result.renames.map { it.from.displayName to it.to.name }.toSet())
        assertTrue(result.ambiguous.isEmpty())
    }

    @Test
    fun `two same-size pairs are told apart by the name when the times agree`() {
        val result = RenameMatcher.pair(
            listOf(gone("20261106_101010_in_0501.ogg", 900L), gone("20261107_090000_out_0502.ogg", 900L)),
            listOf(listed("20261107_090000_out_0502 Sam.ogg", 900L), listed("20261106_101010_in_0501 Dana.ogg", 900L)),
        )

        assertEquals(
            setOf(
                "20261106_101010_in_0501.ogg" to "20261106_101010_in_0501 Dana.ogg",
                "20261107_090000_out_0502.ogg" to "20261107_090000_out_0502 Sam.ogg",
            ),
            result.renames.map { it.from.displayName to it.to.name }.toSet(),
        )
    }

    @Test
    fun `nothing missing means nothing to pair`() {
        assertTrue(RenameMatcher.pair(emptyList(), listOf(listed("a.ogg", 1L))).renames.isEmpty())
    }
}
