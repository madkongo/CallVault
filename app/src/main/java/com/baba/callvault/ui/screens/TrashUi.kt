/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.R
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.LibraryTextDeleter
import com.baba.callvault.data.transcripts.db.TrashEntry
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.trash.key
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.DeleteDefault
import com.baba.callvault.data.trash.EmptyOutcome
import com.baba.callvault.data.trash.KeptReason
import com.baba.callvault.data.trash.RestoreResult
import com.baba.callvault.data.trash.TrashDeleteRouter
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.data.trash.TrashSettings
import com.baba.callvault.ui.common.BidiText
import com.baba.callvault.ui.common.RecordingLabel
import kotlin.coroutines.cancellation.CancellationException

/**
 * The trash screen's and the delete dialog's pure rules (#539 part C, design §1.3), kept out of Compose so they are tested on
 * the JVM: which dialog a delete shows, how the list is grouped, what a row may do, when a keep-time change must be confirmed
 * (F17), and which words a result is told in.
 */
object TrashUi {

    /** Which dialog a whole-recording or text delete shows. */
    enum class DialogMode {
        /** Layout B: Move to trash / Delete permanently, Remember my choice. */
        ASK,
        /** "Always move to trash": a plain "Move to trash?" confirm. */
        CONFIRM_TRASH,
        /** Trash off, or "Always delete permanently": today's dialog, unchanged. */
        PERMANENT,
    }

    /** What a trash row shows beside its name, and what it may do. */
    enum class RowState { NORMAL, WAITING_FOR_DRIVE, FOLDER_UNREACHABLE, BUSY }

    sealed interface KeepChange {
        data object Nothing : KeepChange
        data class Apply(val days: Int) : KeepChange
        /** F17: [count] items would be deleted for good by the change; ask first. */
        data class Confirm(val from: Int, val to: Int, val count: Int) : KeepChange
    }

    /** One sentence a result is told in; [count] how many items it covers. */
    enum class Note {
        RESTORED, RESTORED_DRIVE_GONE, NAME_TAKEN, NEWER_TEXT, FOLDER_UNREACHABLE, STORAGE_UNKNOWN, NOT_IN_TRASH, FILES_GONE,
        DELETED, FILE_STAYS_OLD_FOLDER, KEPT_DRIVE_CHANGED, KEPT_UNKNOWN, KEPT_FOLDER_UNREACHABLE, KEPT_BUSY, KEPT_FAILED,
        KEPT_FINISHING, ACTION_FAILED, KEPT_HELD,
        /** Review M7: an act that threw partway; earlier items may already be done, so "nothing changed" would not be true. */
        ACTION_PARTIAL,
    }

    data class Notice(val note: Note, val count: Int)

    /** Entries due on the same day, "Deleted for good in [daysLeft] days". */
    data class Group(val daysLeft: Int, val entries: List<TrashEntry>)

    /** The keep choices the Settings row offers, in order (Off, 7, 14, 30, 60, 90). */
    val KEEP_OPTIONS: List<Int> = TrashSettings.KEEP_CHOICES

    /**
     * The dialog for a delete, from the router's [mustAsk] and [choiceFor] (part B). A router that cannot answer (it throws)
     * shows today's permanent dialog, which still asks the user before anything is deleted: never a silent guess.
     */
    fun dialogMode(
        settings: TrashSettings,
        mustAsk: (TrashSettings) -> Boolean = TrashDeleteRouter::mustAsk,
        choiceFor: (DeleteChoice?, TrashSettings) -> DeleteChoice = TrashDeleteRouter::choiceFor,
    ): DialogMode = try {
        when {
            mustAsk(settings) -> DialogMode.ASK
            choiceFor(null, settings) == DeleteChoice.TRASH -> DialogMode.CONFIRM_TRASH
            else -> DialogMode.PERMANENT
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        DialogMode.PERMANENT
    }

    /** "Remember my choice": the "When I delete" value that makes the next delete do [choice] without asking. */
    fun rememberedDefault(choice: DeleteChoice): DeleteDefault = when (choice) {
        DeleteChoice.TRASH -> DeleteDefault.TRASH
        DeleteChoice.PERMANENT -> DeleteDefault.PERMANENT
    }

    /** When [entry] is due: `trashedAt + min(entry.keepDays, current)` days (contracts, design correction 3); Off keeps its own. */
    fun dueAt(entry: TrashEntry, currentKeepDays: Int): Long {
        val days = if (currentKeepDays <= TrashSettings.KEEP_OFF) entry.keepDays else minOf(entry.keepDays, currentKeepDays)
        return entry.trashedAt + days * TrashEntry.DAY_MS
    }

    /** Whole days until [entry] is due, a part day counted as a day; 0 when it is due already. */
    fun daysLeft(entry: TrashEntry, currentKeepDays: Int, now: Long): Int {
        val left = dueAt(entry, currentKeepDays) - now
        if (left <= 0L) return 0
        return ((left + TrashEntry.DAY_MS - 1) / TrashEntry.DAY_MS).toInt()
    }

    /** The screen's groups: soonest due first; inside a group the newest delete first. */
    fun groups(entries: List<TrashEntry>, currentKeepDays: Int, now: Long): List<Group> =
        entries.groupBy { daysLeft(it, currentKeepDays, now) }
            .toSortedMap()
            .map { (days, list) -> Group(days, list.sortedByDescending { it.trashedAt }) }

    /**
     * A row's state. A step in progress (MOVING, RESTORING, EMPTYING) or an UNRECOGNISED state is BUSY and offers nothing
     * (unknown means keep). [kept] is the last reason this screen was given for keeping the entry.
     */
    fun rowState(entry: TrashEntry, kept: KeptReason?): RowState = when {
        entry.state != TrashState.IN_TRASH -> RowState.BUSY
        kept == KeptReason.FOLDER_UNREACHABLE -> RowState.FOLDER_UNREACHABLE
        kept == KeptReason.UNKNOWN -> RowState.WAITING_FOR_DRIVE
        else -> RowState.NORMAL
    }

    /**
     * Whether "Empty trash" may be tapped: the trash was read, nothing is running, and at least one entry is settled in the trash
     * (an entry mid-step is kept by the empty anyway). An empty or unread trash has nothing to empty.
     */
    fun canEmpty(loaded: Boolean, loadFailed: Boolean, busy: Boolean, entries: List<TrashEntry>): Boolean =
        loaded && !loadFailed && !busy && entries.any { it.state == TrashState.IN_TRASH }

    /** A row's call length, written as the Recordings list writes it ("0:35", "1:02:03"), never as a clock time. */
    fun durationText(durationMs: Long?): String? = durationMs?.takeIf { it > 0 }?.let { formatCallDuration(it / 1000) }

    /**
     * A row's title: the label stored with the entry (the contact the call was saved under), else the one [resolved] for its name
     * (a transcript or summary entry stores none: the contact or number, as the Recordings rows show it), else the file's own label.
     */
    fun titleOf(entry: TrashEntry, resolved: Map<String, String>): String =
        entry.label?.takeIf { it.isNotBlank() }?.let(BidiText::isolate)
            ?: resolved[entry.displayName]?.takeIf { it.isNotBlank() }
            ?: RecordingLabel.forName(entry.displayName)

    /**
     * The keep-time line of the delete dialogs: its plural follows the days, so "it" or "them" is chosen by [count] (how many calls
     * the delete covers). [confirm]: the plain "Always move to trash" confirm, else the Ask-each-time choice.
     */
    fun keepLine(count: Int, confirm: Boolean): Int = when {
        confirm && count > 1 -> R.plurals.trash_confirm_message_many
        confirm -> R.plurals.trash_confirm_message
        count > 1 -> R.plurals.trash_choice_move_desc_many
        else -> R.plurals.trash_choice_move_desc
    }

    /** F9: a lost folder cannot be restored into. */
    fun canRestore(state: RowState): Boolean = state == RowState.NORMAL || state == RowState.WAITING_FOR_DRIVE

    /** F9: Delete permanently stays for a lost folder (it removes the data and the entry; the file stays there). */
    fun canDelete(state: RowState): Boolean = state != RowState.BUSY

    /** F17: [dueCount] is what `RecordingTrash.dueIfKeepDays(to)` returned. */
    fun keepChange(from: Int, to: Int, dueCount: Int): KeepChange = when {
        to == from -> KeepChange.Nothing
        dueCount > 0 -> KeepChange.Confirm(from, to, dueCount)
        else -> KeepChange.Apply(to)
    }

    /** A restore's results, in words: the restored ones counted, each other result once with its count. */
    fun restoreNotices(results: Map<TrashKey, RestoreResult>): List<Notice> {
        val notes = results.values.map { r ->
            when (r) {
                is RestoreResult.Restored -> if (r.driveCopyGone) Note.RESTORED_DRIVE_GONE else Note.RESTORED
                RestoreResult.NameTaken -> Note.NAME_TAKEN
                RestoreResult.NewerText -> Note.NEWER_TEXT
                RestoreResult.FolderUnreachable -> Note.FOLDER_UNREACHABLE
                RestoreResult.Unknown -> Note.STORAGE_UNKNOWN
                RestoreResult.NotInTrash -> Note.NOT_IN_TRASH
                RestoreResult.FilesGone -> Note.FILES_GONE
            }
        }
        return counted(notes)
    }

    /**
     * An empty's outcome, in words. An emptied key that this screen last saw as FOLDER_UNREACHABLE ([unreachableBefore]) is told
     * as "the file stays in the old folder" (F9), never as plainly deleted. A kept key is never told as deleted.
     */
    fun emptyNotices(outcome: EmptyOutcome, unreachableBefore: Set<TrashKey>): List<Notice> {
        val emptied = outcome.emptied.map { if (it in unreachableBefore) Note.FILE_STAYS_OLD_FOLDER else Note.DELETED }
        val kept = outcome.kept.values.map { reason ->
            when (reason) {
                KeptReason.DRIVE_CHANGED -> Note.KEPT_DRIVE_CHANGED
                KeptReason.UNKNOWN -> Note.KEPT_UNKNOWN
                KeptReason.FOLDER_UNREACHABLE -> Note.KEPT_FOLDER_UNREACHABLE
                KeptReason.FROZEN, KeptReason.BUSY -> Note.KEPT_BUSY
                KeptReason.FAILED -> Note.KEPT_FAILED
                KeptReason.FINISHING -> Note.KEPT_FINISHING
                KeptReason.HELD -> Note.KEPT_HELD
            }
        }
        return counted(emptied + kept)
    }

    /** Each note once, in [Note] order, with how many times it came. */
    private fun counted(notes: List<Note>): List<Notice> =
        notes.groupingBy { it }.eachCount().toSortedMap().map { (note, n) -> Notice(note, n) }

    /** Which words a delete-forever or empty confirm uses (review M7). */
    enum class ForgetWords { WITH_TEXTS, PLAIN }

    /**
     * "…with its transcript, summary and notes" is true only of a recording; a transcript or summary entry goes alone. So the
     * longer words are used only when every entry concerned is a recording, the plain ones otherwise.
     */
    fun forgetWords(kinds: Set<TrashKind>): ForgetWords =
        if (kinds.isNotEmpty() && kinds.all { it == TrashKind.RECORDING }) ForgetWords.WITH_TEXTS else ForgetWords.PLAIN

    /**
     * The exact entries a text trash batch made, for its Undo: per name it deleted, the newest entry of the page's kind trashed
     * at or after [since] (when the batch started). An older trash of the same text is never restored by this Undo.
     */
    fun textUndoKeys(result: LibraryTextDeleter.BatchResult, entries: List<TrashEntry>, since: Long): List<TrashKey> {
        val kind = if (result.page == LibraryRowActions.Page.Summaries) TrashKind.SUMMARY else TrashKind.TRANSCRIPT
        return result.deleted.mapNotNull { name ->
            entries.filter { it.displayName == name && it.kind == kind && it.trashedAt >= since && it.state == TrashState.IN_TRASH }
                .maxByOrNull { it.trashedAt }
                ?.key()
        }
    }

    /** "Remember my choice" is saved only once the act it was ticked for has happened (not when a follow-up step is cancelled). */
    fun rememberToSave(choice: DeleteChoice, remember: Boolean, acted: Boolean): DeleteDefault? =
        if (remember && acted) rememberedDefault(choice) else null
}
