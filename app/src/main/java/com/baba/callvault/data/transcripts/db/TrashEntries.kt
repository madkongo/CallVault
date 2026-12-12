/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.TypeConverter
import kotlinx.coroutines.flow.Flow

/*
 * The trash bin (BabApps #539, design docs/dev-notes/2026-12-09-design-user-features.md §1.5). transcripts.db v16, new tables only.
 * SHARED TYPES, frozen by the Phase 0 contracts (docs/dev-notes/2026-12-10-trash-contracts.md): no part changes a column, a key
 * string or an enum constant here. A change goes back through the contracts owner.
 */

/** What a trash entry holds. An unknown key (a row from a newer build) reads as RECORDING: the kind that hides more, never less. */
enum class TrashKind(val key: String) {
    RECORDING("recording"),
    TRANSCRIPT("transcript"),
    SUMMARY("summary");

    val isText: Boolean get() = this != RECORDING

    companion object {
        fun fromKey(key: String): TrashKind = entries.firstOrNull { it.key == key } ?: RECORDING
    }
}

/**
 * The crash journal of one entry (design §1.5, failure walk F1, F2). Written BEFORE the act it names, so an app start finds a
 * half-done step and finishes it as what it was (a half-done trash is finished as a trash, never as a delete; A10).
 * [UNRECOGNISED] is a key this build does not know: every actor leaves such an entry alone (unknown means keep).
 */
enum class TrashState(val key: String) {
    MOVING("moving"),
    IN_TRASH("in_trash"),
    RESTORING("restoring"),
    EMPTYING("emptying"),
    UNRECOGNISED("unrecognised");

    companion object {
        fun fromKey(key: String): TrashState = entries.firstOrNull { it.key == key } ?: UNRECOGNISED
    }
}

/**
 * Where the PHONE copy of a recording entry is. [NONE]: no phone copy (Drive-only). [MOVED]: in `<device folder>/.CallVault trash/`
 * at [TrashEntry.trashLocalUri]. [MARKED]: left where it was, only marked (the provider cannot move, or the trash folder could
 * not be made; F4, F5). An unknown key reads as MARKED: the file is treated as being at its original URI, which is where an
 * un-moved file is.
 */
enum class LocalPlacement(val key: String) {
    NONE("none"),
    MOVED("moved"),
    MARKED("marked");

    companion object {
        fun fromKey(key: String): LocalPlacement = entries.firstOrNull { it.key == key } ?: MARKED
    }
}

class TrashConverters {
    @TypeConverter fun kindToKey(kind: TrashKind): String = kind.key
    @TypeConverter fun kindFromKey(key: String): TrashKind = TrashKind.fromKey(key)
    @TypeConverter fun stateToKey(state: TrashState): String = state.key
    @TypeConverter fun stateFromKey(key: String): TrashState = TrashState.fromKey(key)
    @TypeConverter fun placementToKey(placement: LocalPlacement): String = placement.key
    @TypeConverter fun placementFromKey(key: String): LocalPlacement = LocalPlacement.fromKey(key)
}

/**
 * One thing in the trash, keyed by (recording name, [kind], [trashedAt]): a name can hold a RECORDING entry and, from earlier text
 * deletes, TRANSCRIPT or SUMMARY entries at the same time, and several of one kind (nothing trashed is silently replaced). A writer
 * that finds its key taken uses the next free millisecond.
 *
 * @param hidesName true: every list, count and search hides [displayName] while this entry exists ([com.baba.callvault.data.trash.TrashedKeys]).
 *   False only for a RECORDING entry that took some copies while another copy stays in the library (U9 with a Drive copy the
 *   timeout may not touch), and for text entries (their rows were moved out, so there is nothing to hide).
 * @param keepDays the keep setting when trashed; the entry is due at `trashedAt + keepDays days`. 0 never occurs in a stored entry
 *   (trash off means no entry is written).
 * @param origLocalUri the phone copy's URI before the trash; [localParentUri] the folder it was in (the move-back target).
 * @param trashLocalUri the phone copy's URI inside `.CallVault trash/` ([LocalPlacement.MOVED] only).
 * @param localSize / [localModified], [driveSize] / [driveModified]: the identity read before the act. Nothing is deleted or
 *   restored unless the document still matches it (the PendingCopy identity rule, F6).
 * @param sidecarUris the phone sidecars, newline-separated, at their CURRENT place (inside the trash folder when moved). "" none.
 * @param catalogJson the dropped recordings.db catalog row, for restore; null for text entries.
 * @param label / [appKey] / [durationMs] / [bytes]: what the trash screen shows without touching a provider. [bytes] counts the
 *   PHONE copy and phone sidecars only (the space the trash costs this phone; §1.7). Text entries: 0.
 * @param lastTryAt when an automatic step last tried this entry (the daily retry of F8); 0 never.
 */
@Entity(tableName = "trash_entries", primaryKeys = ["displayName", "kind", "trashedAt"])
data class TrashEntry(
    val displayName: String,
    val kind: TrashKind,
    val state: TrashState,
    val hidesName: Boolean,
    val trashedAt: Long,
    val keepDays: Int,
    val localPlacement: LocalPlacement,
    val origLocalUri: String?,
    val localParentUri: String?,
    val trashLocalUri: String?,
    val localSize: Long?,
    val localModified: Long?,
    val driveUri: String?,
    val driveSize: Long?,
    val driveModified: Long?,
    val sidecarUris: String,
    val catalogJson: String?,
    val label: String?,
    val appKey: String?,
    val durationMs: Long?,
    val bytes: Long,
    val lastTryAt: Long,
) {
    /** When this entry is due to be deleted for good. */
    fun dueAt(): Long = trashedAt + keepDays * DAY_MS

    /** The phone copy's current URI: in the trash folder when moved, where it always was when marked; null when there is none. */
    fun currentLocalUri(): String? = when (localPlacement) {
        LocalPlacement.MOVED -> trashLocalUri
        LocalPlacement.MARKED -> origLocalUri
        LocalPlacement.NONE -> null
    }

    fun sidecarList(): List<String> = sidecarUris.split('\n').filter { it.isNotBlank() }

    companion object {
        const val DAY_MS: Long = 24L * 60 * 60 * 1000

        fun joinSidecars(uris: Collection<String>): String = uris.filter { it.isNotBlank() }.joinToString("\n")
    }
}

/**
 * The text a transcript or summary delete moved out of its tables (T1-T4), written in the deleter's OWN transaction before the
 * rows go, keyed like its [TrashEntry] (name, kind, trashedAt). [kind] is TRANSCRIPT or SUMMARY, never RECORDING. [payload] is part D's JSON (versioned inside the JSON); only part D
 * reads or writes it.
 */
@Entity(tableName = "trash_text", primaryKeys = ["displayName", "kind", "trashedAt"])
data class TrashTextEntry(
    val displayName: String,
    val kind: TrashKind,
    val payload: String,
    val trashedAt: Long,
)

/** Count and phone bytes of everything in the trash, for the Settings row and the screen header. */
data class TrashTotals(val count: Int, val bytes: Long)

@Dao
abstract class TrashDao {

    // --- entries ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun put(entry: TrashEntry)

    @Query("SELECT * FROM trash_entries WHERE displayName = :displayName AND kind = :kind AND trashedAt = :trashedAt")
    abstract suspend fun find(displayName: String, kind: TrashKind, trashedAt: Long): TrashEntry?

    /** Every entry of [displayName] of one [kind], newest first. */
    @Query("SELECT * FROM trash_entries WHERE displayName = :displayName AND kind = :kind ORDER BY trashedAt DESC")
    abstract suspend fun entriesOf(displayName: String, kind: TrashKind): List<TrashEntry>

    @Query("SELECT * FROM trash_entries WHERE displayName = :displayName")
    abstract suspend fun entriesFor(displayName: String): List<TrashEntry>

    @Query("SELECT * FROM trash_entries ORDER BY trashedAt DESC")
    abstract suspend fun all(): List<TrashEntry>

    @Query("SELECT * FROM trash_entries ORDER BY trashedAt DESC")
    abstract fun observeAll(): Flow<List<TrashEntry>>

    @Query("SELECT * FROM trash_entries WHERE state = :state")
    abstract suspend fun inState(state: TrashState): List<TrashEntry>

    /** IN_TRASH entries due at or before [now] (keepDays > 0), oldest first. */
    @Query("SELECT * FROM trash_entries WHERE state = 'in_trash' AND keepDays > 0 AND trashedAt + keepDays * 86400000 <= :now ORDER BY trashedAt ASC")
    abstract suspend fun dueAt(now: Long): List<TrashEntry>

    /** IN_TRASH recording entries that hold a phone copy, oldest first: what the low-space empty may take (F13). */
    @Query("SELECT * FROM trash_entries WHERE state = 'in_trash' AND kind = 'recording' AND localPlacement != 'none' ORDER BY trashedAt ASC")
    abstract suspend fun oldestWithPhoneCopy(): List<TrashEntry>

    /** Returns the number of rows changed: 0 means the entry is gone (another step finished it), which the caller must honour. */
    @Query("UPDATE trash_entries SET state = :state, lastTryAt = :lastTryAt WHERE displayName = :displayName AND kind = :kind AND trashedAt = :trashedAt")
    abstract suspend fun setState(displayName: String, kind: TrashKind, trashedAt: Long, state: TrashState, lastTryAt: Long): Int

    @Query("DELETE FROM trash_entries WHERE displayName = :displayName AND kind = :kind AND trashedAt = :trashedAt")
    abstract suspend fun remove(displayName: String, kind: TrashKind, trashedAt: Long): Int

    /** Every TRANSCRIPT and SUMMARY entry of [displayName] (never a RECORDING one): the delete cascade (F14). */
    @Query("DELETE FROM trash_entries WHERE displayName = :displayName AND kind != 'recording'")
    abstract suspend fun removeTextEntriesFor(displayName: String): Int

    @Query("SELECT DISTINCT displayName FROM trash_entries WHERE hidesName = 1")
    abstract suspend fun hiddenNames(): List<String>

    @Query("SELECT DISTINCT displayName FROM trash_entries WHERE hidesName = 1")
    abstract fun observeHiddenNames(): Flow<List<String>>

    /** Every document URI an entry holds (phone original, phone trash, Drive), for [com.baba.callvault.data.trash.TrashedKeys]. */
    @Query("SELECT origLocalUri FROM trash_entries WHERE origLocalUri IS NOT NULL UNION SELECT trashLocalUri FROM trash_entries WHERE trashLocalUri IS NOT NULL UNION SELECT driveUri FROM trash_entries WHERE driveUri IS NOT NULL")
    abstract suspend fun documentUris(): List<String>

    @Query("SELECT COUNT(*) AS count, COALESCE(SUM(bytes), 0) AS bytes FROM trash_entries")
    abstract suspend fun totals(): TrashTotals

    @Query("SELECT COUNT(*) AS count, COALESCE(SUM(bytes), 0) AS bytes FROM trash_entries")
    abstract fun observeTotals(): Flow<TrashTotals>

    // --- text payloads (part D's) ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putText(entry: TrashTextEntry)

    @Query("SELECT * FROM trash_text WHERE displayName = :displayName AND kind = :kind AND trashedAt = :trashedAt")
    abstract suspend fun text(displayName: String, kind: TrashKind, trashedAt: Long): TrashTextEntry?

    @Query("DELETE FROM trash_text WHERE displayName = :displayName AND kind = :kind AND trashedAt = :trashedAt")
    abstract suspend fun removeText(displayName: String, kind: TrashKind, trashedAt: Long): Int

    /** Every text payload of [displayName]: the delete cascade takes them with the recording (F14). */
    @Query("DELETE FROM trash_text WHERE displayName = :displayName")
    abstract suspend fun removeAllTextFor(displayName: String): Int
}
