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
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.TypeConverter
import kotlinx.coroutines.flow.Flow

/** Which page's text a delete stamp is about (G11 R2-H1): a stamp of one kind never stops a run of the other. */
enum class TextKind(val key: String) {
    TRANSCRIPT("transcript"),
    SUMMARY("summary");

    companion object {
        /** An unknown key is a row from a newer build: it is read as TRANSCRIPT, the kind that blocks more (never less). */
        fun fromKey(key: String): TextKind = entries.firstOrNull { it.key == key } ?: TRANSCRIPT
    }
}

class TextKindConverter {
    @TypeConverter fun toKey(kind: TextKind): String = kind.key
    @TypeConverter fun fromKey(key: String): TextKind = TextKind.fromKey(key)
}

/**
 * "The user deleted this recording's [kind] text" (G11 §2.3, N2-108). Written in the delete's own transaction.
 *
 * [id] is a database sequence (AUTOINCREMENT: never reused, even after a prune), so a run compares it with the sequence read when
 * it was REQUESTED and no wall clock is ever compared (L3). One row per (name, kind): a re-stamp is a REPLACE, which deletes the
 * old row and inserts a new one with a NEW, higher id ([TextDeleteDao.stamp]; `@Upsert` would keep the old id). [createdAt] is
 * used only for the 7-day prune, never for ordering.
 */
@Entity(
    tableName = "text_delete_stamps",
    indices = [Index(value = ["displayName", "kind"], unique = true)],
)
data class TextDeleteStampEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val displayName: String,
    val kind: TextKind,
    val createdAt: Long,
)

/**
 * "The `.md` beside this recording, and its Drive copy, may still hold deleted text" (G11 §2.3, R2-M4). Written in the delete's
 * own transaction whatever the sidecar setting; removed by [com.baba.callvault.system.interop.TextSidecarRefreshWorker] only after
 * both sides were positively brought in line. [since] rises on every new mark ([TextDeleteDao.markDirty]), so the worker clears a
 * row only if no delete marked it again while it ran. [attempts] counts failed runs, for the log.
 */
@Entity(tableName = "sidecar_dirty")
data class SidecarDirtyEntry(
    @PrimaryKey val displayName: String,
    val since: Long,
    val attempts: Int,
)

/**
 * "The user deleted this recording's transcript" (BabApps #475): a LASTING mark, never pruned (a stamp is pruned after 7 days).
 * Every automatic transcription path (the nightly sweep and the queue drain's pick, an after-call run, any run not tapped by the
 * user) skips a marked recording, so deleted words never come back on their own. Only the user's own Transcribe or Transcribe
 * again clears it. A rename and a merge carry it (the later [deletedAt] wins).
 */
@Entity(tableName = "user_deleted_text")
data class UserDeletedTextEntry(
    @PrimaryKey val displayName: String,
    val deletedAt: Long,
)

@Dao
abstract class TextDeleteDao {

    // --- stamps ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun insertStamp(entry: TextDeleteStampEntry): Long

    /** Stamps [kind] for [displayName] with a new, higher id (REPLACE, never an update in place). Returns the id. */
    open suspend fun stamp(displayName: String, kind: TextKind, now: Long): Long =
        insertStamp(TextDeleteStampEntry(displayName = displayName, kind = kind, createdAt = now))

    /** The highest stamp id ever handed out that is still held; null when there is none. */
    @Query("SELECT MAX(id) FROM text_delete_stamps")
    abstract suspend fun maxId(): Long?

    @Query("SELECT id FROM text_delete_stamps WHERE displayName = :displayName AND kind = :kind")
    abstract suspend fun newestId(displayName: String, kind: TextKind): Long?

    @Query("SELECT * FROM text_delete_stamps WHERE displayName = :displayName ORDER BY id")
    abstract suspend fun stampsFor(displayName: String): List<TextDeleteStampEntry>

    @Query("DELETE FROM text_delete_stamps WHERE createdAt < :cutoff")
    abstract suspend fun pruneOlderThan(cutoff: Long): Int

    @Query("DELETE FROM text_delete_stamps WHERE displayName = :displayName AND kind = :kind")
    protected abstract suspend fun dropStamp(displayName: String, kind: TextKind)

    @Query("UPDATE text_delete_stamps SET displayName = :to WHERE displayName = :from AND kind = :kind")
    protected abstract suspend fun moveStamp(from: String, to: String, kind: TextKind)

    // --- the lasting "the user deleted this transcript" mark (#475) ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun putUserDeleted(entry: UserDeletedTextEntry)

    /** Marks [displayName]'s transcript as deleted by the user. Call it inside the delete's transaction. */
    open suspend fun markUserDeleted(displayName: String, now: Long) {
        val old = userDeleted(displayName)
        putUserDeleted(UserDeletedTextEntry(displayName, maxOf(now, old?.deletedAt ?: Long.MIN_VALUE)))
    }

    @Query("SELECT * FROM user_deleted_text WHERE displayName = :displayName")
    abstract suspend fun userDeleted(displayName: String): UserDeletedTextEntry?

    @Query("SELECT displayName FROM user_deleted_text")
    abstract suspend fun allUserDeleted(): List<String>

    /** The user asked for this recording to be transcribed (a tap): automatic paths may take it again. */
    @Query("DELETE FROM user_deleted_text WHERE displayName = :displayName")
    abstract suspend fun clearUserDeleted(displayName: String)

    /** A merge: [to] is marked when any of [from] is, with the latest time (the max rule, as for stamps). */
    open suspend fun carryUserDeleted(from: Collection<String>, to: String) {
        val latest = from.mapNotNull { userDeleted(it)?.deletedAt }.maxOrNull() ?: return
        markUserDeleted(to, latest)
    }

    // --- dirty marks ---

    @Query("SELECT * FROM sidecar_dirty WHERE displayName = :displayName")
    abstract suspend fun dirty(displayName: String): SidecarDirtyEntry?

    @Query("SELECT * FROM sidecar_dirty ORDER BY displayName")
    abstract suspend fun allDirty(): List<SidecarDirtyEntry>

    @Query("SELECT COUNT(*) FROM sidecar_dirty")
    abstract suspend fun dirtyCount(): Int

    /** Every mark's [SidecarDirtyEntry.since]; the Transcripts page counts the old ones (the 10-minute notice). */
    @Query("SELECT since FROM sidecar_dirty")
    abstract fun observeDirtySince(): Flow<List<Long>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun putDirty(entry: SidecarDirtyEntry)

    /**
     * Marks [displayName] dirty. [SidecarDirtyEntry.since] always RISES (at least one above the old mark), so a worker that read
     * the old mark can tell it was marked again while it ran. Call it inside the delete's transaction.
     */
    open suspend fun markDirty(displayName: String, now: Long) {
        val old = dirty(displayName)
        putDirty(SidecarDirtyEntry(displayName, since = maxOf(now, (old?.since ?: Long.MIN_VALUE) + 1), attempts = 0))
    }

    /** Clears the mark only if it is still the one the worker read (compare and set). True when cleared. */
    @Query("DELETE FROM sidecar_dirty WHERE displayName = :displayName AND since = :since")
    abstract suspend fun clearDirtyIf(displayName: String, since: Long): Int

    @Query("UPDATE sidecar_dirty SET attempts = attempts + 1 WHERE displayName = :displayName AND since = :since")
    abstract suspend fun countFailedRun(displayName: String, since: Long): Int

    @Query("DELETE FROM sidecar_dirty WHERE displayName = :displayName")
    protected abstract suspend fun dropDirty(displayName: String)

    /**
     * A rename moves every mark to [to] (G11 §2.3, R3-M2; #475). Run it inside the rename's own transaction. Clashes never fail it:
     * - the lasting user-deleted mark: kept on [to] with the later time;
     * - dirty: if [to] is already marked, one row stays with a `since` above both (so a worker that read either mark never
     *   clears the merged one by compare-and-set; review r1 LOW) and the larger `attempts`;
     * - stamps, per kind: if [to] already has a stamp of that kind, the one with the HIGHER id is kept, the other deleted;
     *   otherwise the stamp moves with its kind and id.
     */
    open suspend fun rekeyMarks(from: String, to: String) {
        if (from == to) return
        rekeyTextTrash(from, to)
        val moving = dirty(from)
        if (moving != null) {
            val there = dirty(to)
            dropDirty(from)
            putDirty(
                if (there == null) moving.copy(displayName = to)
                else SidecarDirtyEntry(to, since = maxOf(there.since, moving.since) + 1, attempts = maxOf(there.attempts, moving.attempts)),
            )
        }
        val deleted = userDeleted(from)
        if (deleted != null) {
            clearUserDeleted(from)
            markUserDeleted(to, deleted.deletedAt) // max with a mark [to] already has
        }
        for (kind in TextKind.entries) {
            val fromId = newestId(from, kind) ?: continue
            val toId = newestId(to, kind)
            if (toId != null && toId > fromId) {
                dropStamp(from, kind)
                continue
            }
            if (toId != null) dropStamp(to, kind)
            moveStamp(from, to, kind)
        }
    }

    // --- the text trash (#539 part D): a rename carries trashed transcripts and summaries with the rest of the name's text ---

    @Query("SELECT * FROM trash_entries WHERE displayName = :displayName AND kind != 'recording'")
    protected abstract suspend fun textTrashEntries(displayName: String): List<TrashEntry>

    @Query("SELECT * FROM trash_text WHERE displayName = :displayName")
    protected abstract suspend fun textTrashPayloads(displayName: String): List<TrashTextEntry>

    @Query("SELECT COUNT(*) FROM trash_entries WHERE displayName = :displayName AND kind = :kind AND trashedAt = :trashedAt")
    protected abstract suspend fun trashEntryCount(displayName: String, kind: TrashKind, trashedAt: Long): Int

    @Query("SELECT COUNT(*) FROM trash_text WHERE displayName = :displayName AND kind = :kind AND trashedAt = :trashedAt")
    protected abstract suspend fun trashPayloadCount(displayName: String, kind: TrashKind, trashedAt: Long): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertTrashEntry(entry: TrashEntry)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertTrashPayload(entry: TrashTextEntry)

    @Query("DELETE FROM trash_entries WHERE displayName = :displayName AND kind != 'recording'")
    protected abstract suspend fun dropTextTrashEntries(displayName: String)

    @Query("DELETE FROM trash_text WHERE displayName = :displayName")
    protected abstract suspend fun dropTextTrashPayloads(displayName: String)

    /**
     * Moves [from]'s TRANSCRIPT and SUMMARY trash entries and their payloads to [to] (a RECORDING entry is a trashed FILE of an
     * earlier recording of that name and stays). Nothing is replaced: an entry whose key is taken under [to] moves to the next free
     * millisecond, and its payload with it, so the pair stays together. A clash past the bound throws: the rename rolls back.
     */
    private suspend fun rekeyTextTrash(from: String, to: String) {
        val entries = textTrashEntries(from)
        val payloads = textTrashPayloads(from)
        if (entries.isEmpty() && payloads.isEmpty()) return
        val moved = HashMap<Pair<TrashKind, Long>, Long>()
        for (e in entries) {
            val at = freeSlot(e.trashedAt) { trashEntryCount(to, e.kind, it) > 0 || trashPayloadCount(to, e.kind, it) > 0 }
            moved[e.kind to e.trashedAt] = at
            insertTrashEntry(e.copy(displayName = to, trashedAt = at))
        }
        for (p in payloads) {
            val at = moved[p.kind to p.trashedAt] ?: freeSlot(p.trashedAt) { trashPayloadCount(to, p.kind, it) > 0 }
            insertTrashPayload(p.copy(displayName = to, trashedAt = at))
        }
        dropTextTrashEntries(from)
        dropTextTrashPayloads(from)
    }

    /** The first millisecond at or after [wanted] that [taken] says is free; bounded, a throw past the bound rolls back. */
    private suspend fun freeSlot(wanted: Long, taken: suspend (Long) -> Boolean): Long {
        for (at in wanted until wanted + TRASH_SLOT_TRIES) if (!taken(at)) return at
        throw IllegalStateException("no free trash key")
    }

    private companion object {
        const val TRASH_SLOT_TRIES = 1_000L
    }
}
