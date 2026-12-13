/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.transcripts.db.TrashKind

/*
 * SHARED TYPES of the trash bin (BabApps #539), frozen by the Phase 0 contracts (docs/dev-notes/2026-12-10-trash-contracts.md).
 * No part changes these; a change goes back through the contracts owner.
 */

/** What one delete does, after the dialog and the "When I delete" setting are applied. */
enum class DeleteChoice { TRASH, PERMANENT }

/** The "When I delete" setting (`delete_default`). [key] is the stored string; an unknown stored value reads as [ASK]. */
enum class DeleteDefault(val key: String) {
    ASK("ask"),
    TRASH("trash"),
    PERMANENT("permanent");

    companion object {
        fun fromKey(key: String?): DeleteDefault = entries.firstOrNull { it.key == key } ?: ASK
    }
}

/**
 * The key of one trash entry. [trashedAt] is part of it: one name can hold several entries of one kind (a transcript trashed, made
 * again and trashed again), and none may silently replace another (coordinator decision, 2026-12-10).
 */
data class TrashKey(val displayName: String, val kind: TrashKind, val trashedAt: Long)

/** This entry's [TrashKey]. */
fun com.baba.callvault.data.transcripts.db.TrashEntry.key(): TrashKey = TrashKey(displayName, kind, trashedAt)

/**
 * The two trash settings. Implemented by part C ([PreferencesTrashSettings]); every other part reads them through this interface
 * and tests use a fake.
 */
interface TrashSettings {
    /** Days a trashed item is kept; [KEEP_OFF] (0) = the trash is off and every delete is permanent, as before #539. */
    fun keepDays(): Int

    fun setKeepDays(days: Int)

    fun deleteDefault(): DeleteDefault

    fun setDeleteDefault(value: DeleteDefault)

    val isTrashOn: Boolean get() = keepDays() > KEEP_OFF

    companion object {
        const val KEY_KEEP_DAYS = "trash_keep_days"
        const val KEY_DELETE_DEFAULT = "delete_default"
        const val KEEP_OFF = 0
        const val DEFAULT_KEEP_DAYS = 30
        /** The only values the keep setting takes (design §1.3); anything else stored reads as [DEFAULT_KEEP_DAYS]. */
        val KEEP_CHOICES: List<Int> = listOf(KEEP_OFF, 7, 14, 30, 60, 90)
    }
}

/**
 * What a trash request did.
 * @param trashed names whose every asked-for copy is now in the trash (state IN_TRASH).
 * @param markedInPlace the subset of [trashed] whose phone copy could not be moved and was marked where it is (F4, F5).
 * @param survivors copies that were not taken (refused, unknown, folder unreadable), as the deleter reports them, so the existing
 *   survivors dialog can show them. A name with a survivor is NOT in [trashed]; its entry stays in its journal state for the drain.
 * @param failed nothing could be decided for at least one name (the database could not be written, the precondition said no).
 * @param held names a merge or un-merge was working on, which were therefore not touched (BabApps #582): the others went on. Not a failure:
 *   the screen says which call was not moved and why.
 */
data class TrashOutcome(
    val trashed: List<String>,
    val markedInPlace: List<String>,
    val survivors: List<RecordingDeleter.CopyPlace>,
    val failed: Boolean,
    val held: List<String> = emptyList(),
) {
    val isComplete: Boolean get() = survivors.isEmpty() && !failed && held.isEmpty()

    companion object {
        val NOTHING = TrashOutcome(emptyList(), emptyList(), emptyList(), failed = false)
        val NOT_WANTED = TrashOutcome(emptyList(), emptyList(), emptyList(), failed = true)
    }
}

/** Why one restore did not happen, or happened with a caveat. */
sealed interface RestoreResult {
    /** Back in the library. [driveCopyGone]: the Drive copy was removed outside CallVault while trashed (F6). */
    data class Restored(val driveCopyGone: Boolean = false) : RestoreResult

    /** A recording with this name is in the library again (F10). Nothing moved. */
    data object NameTaken : RestoreResult

    /** A newer transcript or summary exists for this call (F15). Nothing changed. */
    data object NewerText : RestoreResult

    /** The old recording folder's permission is gone (F9). Nothing changed. */
    data object FolderUnreachable : RestoreResult

    /** A provider could not answer; the entry is unchanged (unknown means keep). */
    data object Unknown : RestoreResult

    /** No such entry (another tap or the timer finished it first). */
    data object NotInTrash : RestoreResult

    /**
     * Review M2: neither the phone copy nor the Drive copy exists any more (the low-space step took the only phone copy, or it was
     * deleted outside CallVault), so there is no call to put back. The entry stays in the trash, unchanged.
     */
    data object FilesGone : RestoreResult
}

data class RestoreOutcome(val results: Map<TrashKey, RestoreResult>)

/** Why an empty kept an entry. */
enum class KeptReason {
    /** Drive (or the phone provider) did not answer; the timer retries daily (F8). */
    UNKNOWN,
    /** The Drive copy no longer matches the entry: it was kept and given back to the library (F6). */
    DRIVE_CHANGED,
    /** The old folder's permission is gone (F9); only an explicit Delete permanently removes the entry. */
    FOLDER_UNREACHABLE,
    /** The distribution freeze holds the timed empty (F16). Never for a user's own tap. */
    FROZEN,
    /** The entry was not IN_TRASH (a step is in progress, or the state is unrecognised). */
    BUSY,
    FAILED,
    /**
     * Review H1: the files are deleted but a later step (the data cascade, a catalog or store read) failed. The entry stays EMPTYING,
     * so the call stays hidden and the drain runs the rest again; never told as "nothing changed".
     */
    FINISHING,

    /** BabApps #582 D13: a merge or un-merge holds the call; the entry is back in the trash and the next empty tries again. */
    HELD,
}

data class EmptyOutcome(val emptied: List<TrashKey>, val kept: Map<TrashKey, KeptReason>) {
    companion object {
        val NOTHING = EmptyOutcome(emptyList(), emptyMap())
    }
}

/** What the low-space empty did (F13). [enough]: free space is back above the recorder's low-space line. */
data class FreeSpaceOutcome(val freedBytes: Long, val emptied: List<TrashKey>, val enough: Boolean)
