/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** G16 §2.4 (r4 R3-1, H-14): the staging register keeps every field, every caller, and is written durably only when asked. */
class StagingRegisterTest {
    @get:Rule val tmp = TemporaryFolder()
    private var inline = 0
    private val later = ArrayList<java.io.File>()

    @After fun reset() { StagingNote.onSyncForTest = null; NoteSync.runForTest = null; NoteSync.onSyncForTest = null }

    @Test
    fun `rows round-trip with names that hold tabs, commas and percent signs, for all six callers`() {
        val reg = StagingRegister(java.io.File(tmp.root, "staging_docs.tsv"))
        StagingRegister.Caller.entries.forEachIndexed { i, c ->
            assertTrue(reg.add(StagingRegister.Row("content://u/$i", "content://tree", 5L, c, "p$i", "a,b\t%c.ogg", 9L, "/x/$i", listOf("in,1.ogg", "in 2.ogg")), durable = true))
        }
        val again = StagingRegister(java.io.File(tmp.root, "staging_docs.tsv")).rows()
        assertEquals(StagingRegister.Caller.entries.size, again.size)
        assertEquals("a,b\t%c.ogg", again[0].finalName)
        assertEquals(listOf("in,1.ogg", "in 2.ogg"), again[0].mergeInputs)
        assertTrue(reg.remove("content://u/0", durable = true))
        assertEquals(StagingRegister.Caller.entries.size - 1, reg.rows().size)
    }

    @Test
    fun `the stop path writes non-durably and hands the fsync to NoteSync`() {
        StagingNote.onSyncForTest = { inline++ }
        NoteSync.runForTest = { _, task -> task() }
        NoteSync.onSyncForTest = { later += it }
        val reg = StagingRegister(java.io.File(tmp.root, "r.tsv"))
        reg.add(StagingRegister.Row("content://u/1", "t", 1L, StagingRegister.Caller.CALL, "p", "a.ogg", 1L, "/p"), durable = false)
        assertEquals(0, inline)
        assertEquals(1, later.size)
        reg.add(StagingRegister.Row("content://u/2", "t", 1L, StagingRegister.Caller.WAITING, "p", "a.ogg", 1L, "/p"), durable = true)
        assertEquals(1, inline)
    }
}
