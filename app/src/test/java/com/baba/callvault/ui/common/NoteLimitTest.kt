/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

/** #688: new note input stops at 500 chars; a note already longer is never cut. */
class NoteLimitTest {

    private val max = NoteLimit.MAX_CHARS

    @Test
    fun `a letter typed at the limit is refused`() {
        val full = "x".repeat(max)
        assertEquals(full, NoteLimit.accept(full, full + "y"))
        assertEquals(full, NoteLimit.accept(full, "y$full"))
    }

    @Test
    fun `a paste that would pass the limit is cut to what fits`() {
        assertEquals("hello", NoteLimit.accept("hell", "hello")) // under the limit: taken as it is
        val old = "a".repeat(max - 10)
        val result = NoteLimit.accept(old, old.substring(0, 5) + "P".repeat(50) + old.substring(5))
        assertEquals(max, result.length)
        assertEquals(old.substring(0, 5) + "P".repeat(10) + old.substring(5), result)
    }

    @Test
    fun `a long stored note keeps every char and refuses letters but accepts deletions`() {
        val long = "n".repeat(700)
        assertEquals(long, NoteLimit.accept(long, long + "z"))
        assertEquals("n".repeat(699), NoteLimit.accept(long, "n".repeat(699)))
    }

    @Test
    fun `a selection replaced in a long note takes back at most what it held`() {
        val long = "a".repeat(300) + "b".repeat(10) + "c".repeat(390) // 700
        val replaced = NoteLimit.accept(long, "a".repeat(300) + "R".repeat(20) + "c".repeat(390))
        assertEquals(700, replaced.length)
        assertEquals("a".repeat(300) + "R".repeat(10) + "c".repeat(390), replaced)
    }

    @Test
    fun `an emoji is never split at the cut`() {
        val old = "a".repeat(max - 1)
        val result = NoteLimit.accept(old, old + "😀")
        assertEquals(old, result)
    }
}
