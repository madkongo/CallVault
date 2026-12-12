/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.trash

import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.LibraryTextDeleter
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.DeleteDefault
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.ui.screens.TrashUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Part C review fixes (rv-trash-c.md): kind-true words, text Undo, Remember only on a confirmed act. */
class TrashFixRoundTest {

    @Test
    fun `the delete-forever and empty words name transcripts and summaries only when every entry is a recording`() {
        assertEquals(TrashUi.ForgetWords.WITH_TEXTS, TrashUi.forgetWords(setOf(TrashKind.RECORDING)))
        assertEquals(TrashUi.ForgetWords.PLAIN, TrashUi.forgetWords(setOf(TrashKind.TRANSCRIPT)))
        assertEquals(TrashUi.ForgetWords.PLAIN, TrashUi.forgetWords(setOf(TrashKind.SUMMARY)))
        assertEquals(TrashUi.ForgetWords.PLAIN, TrashUi.forgetWords(setOf(TrashKind.RECORDING, TrashKind.TRANSCRIPT)))
        assertEquals(TrashUi.ForgetWords.PLAIN, TrashUi.forgetWords(emptySet()))
    }

    @Test
    fun `a text trash's Undo restores exactly the entries that batch made, never an older trash of the same text`() {
        val since = 1_000L
        val entries = listOf(
            entry("a", 500L, kind = TrashKind.TRANSCRIPT), // an older trash of the same transcript: not this batch's
            entry("a", 1_200L, kind = TrashKind.TRANSCRIPT),
            entry("b", 1_300L, kind = TrashKind.TRANSCRIPT),
            entry("b", 1_300L, kind = TrashKind.SUMMARY), // another page's kind
            entry("c", 1_400L, kind = TrashKind.TRANSCRIPT), // failed in this batch
        )
        val r = LibraryTextDeleter.BatchResult(7, LibraryRowActions.Page.Transcripts, listOf("a", "b"), listOf("c"), 0)
        assertEquals(
            listOf(TrashKey("a", TrashKind.TRANSCRIPT, 1_200L), TrashKey("b", TrashKind.TRANSCRIPT, 1_300L)),
            TrashUi.textUndoKeys(r, entries, since),
        )
        val s = LibraryTextDeleter.BatchResult(8, LibraryRowActions.Page.Summaries, listOf("b"), emptyList(), 0)
        assertEquals(listOf(TrashKey("b", TrashKind.SUMMARY, 1_300L)), TrashUi.textUndoKeys(s, entries, since))
        val none = LibraryTextDeleter.BatchResult(9, LibraryRowActions.Page.Summaries, emptyList(), listOf("a"), 0)
        assertEquals(emptyList<TrashKey>(), TrashUi.textUndoKeys(none, entries, since))
    }

    @Test
    fun `Remember my choice is saved only for an act that happened`() {
        assertEquals(DeleteDefault.TRASH, TrashUi.rememberToSave(DeleteChoice.TRASH, remember = true, acted = true))
        assertEquals(DeleteDefault.PERMANENT, TrashUi.rememberToSave(DeleteChoice.PERMANENT, remember = true, acted = true))
        assertNull("cancelled the which-copies step", TrashUi.rememberToSave(DeleteChoice.PERMANENT, remember = true, acted = false))
        assertNull(TrashUi.rememberToSave(DeleteChoice.TRASH, remember = false, acted = true))
    }
}
