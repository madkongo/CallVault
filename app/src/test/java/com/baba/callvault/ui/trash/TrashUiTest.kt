/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.trash

import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.DeleteDefault
import com.baba.callvault.data.trash.EmptyOutcome
import com.baba.callvault.data.trash.KeptReason
import com.baba.callvault.data.trash.RestoreResult
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.data.trash.TrashSettings
import com.baba.callvault.ui.screens.TrashUi
import com.baba.callvault.ui.screens.TrashUi.DialogMode
import com.baba.callvault.ui.screens.TrashUi.KeepChange
import com.baba.callvault.ui.screens.TrashUi.Note
import com.baba.callvault.ui.screens.TrashUi.Notice
import com.baba.callvault.ui.screens.TrashUi.RowState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #539 part C: the screen's pure rules (grouping, row states, F17, the dialog's layout, the words of a result). */
class TrashUiTest {

    private val now = 100 * DAY

    // --- the contract's own rules for mustAsk / choiceFor, standing in for part B's router until it lands ---
    private val mustAsk: (TrashSettings) -> Boolean = { it.isTrashOn && it.deleteDefault() == DeleteDefault.ASK }
    private val choiceFor: (DeleteChoice?, TrashSettings) -> DeleteChoice = { d, s ->
        when {
            !s.isTrashOn -> DeleteChoice.PERMANENT
            s.deleteDefault() == DeleteDefault.TRASH -> DeleteChoice.TRASH
            s.deleteDefault() == DeleteDefault.PERMANENT -> DeleteChoice.PERMANENT
            else -> requireNotNull(d)
        }
    }

    @Test
    fun `the dialog asks only when the router says so, and shows the plain trash confirm for Always trash`() {
        assertEquals(DialogMode.ASK, TrashUi.dialogMode(FakeTrashSettings(30, DeleteDefault.ASK), mustAsk, choiceFor))
        assertEquals(DialogMode.CONFIRM_TRASH, TrashUi.dialogMode(FakeTrashSettings(30, DeleteDefault.TRASH), mustAsk, choiceFor))
        assertEquals(DialogMode.PERMANENT, TrashUi.dialogMode(FakeTrashSettings(30, DeleteDefault.PERMANENT), mustAsk, choiceFor))
    }

    @Test
    fun `trash off shows today's dialog whatever the delete default says`() {
        DeleteDefault.entries.forEach {
            assertEquals(DialogMode.PERMANENT, TrashUi.dialogMode(FakeTrashSettings(TrashSettings.KEEP_OFF, it), mustAsk, choiceFor))
        }
    }

    @Test
    fun `a router that cannot answer falls back to today's permanent dialog, which asks the user before anything goes`() {
        val throwing: (TrashSettings) -> Boolean = { throw NotImplementedError("stub") }
        assertEquals(DialogMode.PERMANENT, TrashUi.dialogMode(FakeTrashSettings(), throwing, choiceFor))
    }

    @Test
    fun `remember my choice saves the chosen choice as the When I delete setting`() {
        assertEquals(DeleteDefault.TRASH, TrashUi.rememberedDefault(DeleteChoice.TRASH))
        assertEquals(DeleteDefault.PERMANENT, TrashUi.rememberedDefault(DeleteChoice.PERMANENT))
    }

    @Test
    fun `days left use the shorter of the entry's own time and the current setting, and Off keeps the entry's own`() {
        val e = entry("a", trashedAt = now - 5 * DAY, keepDays = 30)
        assertEquals(25, TrashUi.daysLeft(e, currentKeepDays = 30, now = now))
        assertEquals(2, TrashUi.daysLeft(e, currentKeepDays = 7, now = now))
        assertEquals(25, TrashUi.daysLeft(e, currentKeepDays = 90, now = now))
        assertEquals(25, TrashUi.daysLeft(e, currentKeepDays = TrashSettings.KEEP_OFF, now = now))
    }

    @Test
    fun `a part day counts as a whole day left, and an overdue entry has zero`() {
        assertEquals(1, TrashUi.daysLeft(entry("a", trashedAt = now - 30 * DAY + 1, keepDays = 30), 30, now))
        assertEquals(0, TrashUi.daysLeft(entry("b", trashedAt = now - 40 * DAY, keepDays = 30), 30, now))
    }

    @Test
    fun `groups go soonest first, newest first inside a group`() {
        val soonOld = entry("soonOld", trashedAt = now - 28 * DAY - 2 * 3_600_000L)
        val soonNew = entry("soonNew", trashedAt = now - 28 * DAY - 3_600_000L)
        val late = entry("late", trashedAt = now - DAY)
        val groups = TrashUi.groups(listOf(late, soonOld, soonNew), currentKeepDays = 30, now = now)
        assertEquals(listOf(2, 29), groups.map { it.daysLeft })
        assertEquals(listOf("soonNew", "soonOld"), groups[0].entries.map { it.displayName })
        assertEquals(listOf("late"), groups[1].entries.map { it.displayName })
    }

    @Test
    fun `an empty trash has no groups`() {
        assertTrue(TrashUi.groups(emptyList(), 30, now).isEmpty())
    }

    @Test
    fun `row states - a step in progress is busy, Drive unknown is waiting, a lost folder cannot be restored`() {
        val e = entry("a", now)
        assertEquals(RowState.NORMAL, TrashUi.rowState(e, null))
        assertEquals(RowState.WAITING_FOR_DRIVE, TrashUi.rowState(e, KeptReason.UNKNOWN))
        assertEquals(RowState.FOLDER_UNREACHABLE, TrashUi.rowState(e, KeptReason.FOLDER_UNREACHABLE))
        TrashState.entries.filter { it != TrashState.IN_TRASH }.forEach {
            assertEquals(RowState.BUSY, TrashUi.rowState(e.copy(state = it), null))
        }
        assertTrue(TrashUi.canRestore(RowState.NORMAL))
        assertTrue(TrashUi.canRestore(RowState.WAITING_FOR_DRIVE))
        assertFalse(TrashUi.canRestore(RowState.FOLDER_UNREACHABLE))
        assertFalse(TrashUi.canRestore(RowState.BUSY))
        assertTrue("Delete permanently stays for a lost folder (F9)", TrashUi.canDelete(RowState.FOLDER_UNREACHABLE))
        assertFalse(TrashUi.canDelete(RowState.BUSY))
    }

    @Test
    fun `F17 - a keep time that makes items due is confirmed with their count, anything else applies`() {
        assertEquals(KeepChange.Confirm(30, 7, 3), TrashUi.keepChange(from = 30, to = 7, dueCount = 3))
        assertEquals(KeepChange.Apply(7), TrashUi.keepChange(from = 30, to = 7, dueCount = 0))
        assertEquals(KeepChange.Apply(90), TrashUi.keepChange(from = 30, to = 90, dueCount = 0))
        assertEquals(KeepChange.Apply(TrashSettings.KEEP_OFF), TrashUi.keepChange(from = 30, to = TrashSettings.KEEP_OFF, dueCount = 0))
        assertEquals(KeepChange.Nothing, TrashUi.keepChange(from = 30, to = 30, dueCount = 5))
    }

    @Test
    fun `restore results are told in words, restored ones counted, each problem once`() {
        val k = { n: String -> TrashKey(n, TrashKind.RECORDING, 0L) }
        val notices = TrashUi.restoreNotices(
            mapOf(
                k("a") to RestoreResult.Restored(),
                k("b") to RestoreResult.Restored(),
                k("c") to RestoreResult.Restored(driveCopyGone = true),
                k("d") to RestoreResult.NameTaken,
                k("e") to RestoreResult.NewerText,
                k("f") to RestoreResult.FolderUnreachable,
                k("g") to RestoreResult.Unknown,
                k("h") to RestoreResult.NotInTrash,
                k("i") to RestoreResult.Unknown,
            ),
        )
        assertEquals(
            listOf(
                Notice(Note.RESTORED, 2), Notice(Note.RESTORED_DRIVE_GONE, 1), Notice(Note.NAME_TAKEN, 1), Notice(Note.NEWER_TEXT, 1),
                Notice(Note.FOLDER_UNREACHABLE, 1), Notice(Note.STORAGE_UNKNOWN, 2), Notice(Note.NOT_IN_TRASH, 1),
            ),
            notices,
        )
    }

    @Test
    fun `an empty is told as what went and what was kept, and a lost-folder delete says the file stays there`() {
        val a = TrashKey("a", TrashKind.RECORDING, 0L)
        val b = TrashKey("b", TrashKind.RECORDING, 0L)
        val c = TrashKey("c", TrashKind.RECORDING, 0L)
        val d = TrashKey("d", TrashKind.RECORDING, 0L)
        val outcome = EmptyOutcome(
            emptied = listOf(a, b),
            kept = mapOf(c to KeptReason.DRIVE_CHANGED, d to KeptReason.UNKNOWN),
        )
        assertEquals(
            listOf(Notice(Note.DELETED, 1), Notice(Note.FILE_STAYS_OLD_FOLDER, 1), Notice(Note.KEPT_DRIVE_CHANGED, 1), Notice(Note.KEPT_UNKNOWN, 1)),
            TrashUi.emptyNotices(outcome, unreachableBefore = setOf(b)),
        )
    }

    @Test
    fun `a frozen or failed keep is never told as deleted`() {
        val a = TrashKey("a", TrashKind.RECORDING, 0L)
        assertEquals(listOf(Notice(Note.KEPT_BUSY, 1)), TrashUi.emptyNotices(EmptyOutcome(emptyList(), mapOf(a to KeptReason.FROZEN)), emptySet()))
        assertEquals(listOf(Notice(Note.KEPT_FAILED, 1)), TrashUi.emptyNotices(EmptyOutcome(emptyList(), mapOf(a to KeptReason.FAILED)), emptySet()))
    }

    @Test
    fun `the keep choices offered are the contract's, in order`() {
        assertEquals(TrashSettings.KEEP_CHOICES, TrashUi.KEEP_OPTIONS)
    }
}
