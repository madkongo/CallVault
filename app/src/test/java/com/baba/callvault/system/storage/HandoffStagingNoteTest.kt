/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every recoverable staging file, the handoff session's included, carries a StagingNote from the moment it is created: the
 * cut-off rescue and the stuck-mic hand-over both need it to name and mark the file.
 */
class HandoffStagingNoteTest {
    @Test
    fun the_staging_note_is_written_beside_the_file_and_can_be_marked_as_stopped() {
        val staged = File.createTempFile("callvault_staged", ".webm").also { it.deleteOnExit() }
        assertTrue(SafHelper.writeStagingNote(staged, "content://tree/folder", "call.webm", "audio/webm", nowMs = 1234L))
        val note = StagingNote.decode(StagingNote.fileFor(staged).readText())
        assertNotNull(note)
        assertEquals(1234L, note!!.startedAtMillis)
        assertEquals("call.webm", note.fileName)
        assertEquals(OrphanStop.NONE, note.orphanStop)
        assertTrue(StagingNote.markOrphanStop(staged, OrphanStop.CALL_ENDED, 30, appCall = false, durable = false))
        assertEquals(OrphanStop.CALL_ENDED, StagingNote.decode(StagingNote.fileFor(staged).readText())!!.orphanStop)
        StagingNote.fileFor(staged).delete()
    }
}
