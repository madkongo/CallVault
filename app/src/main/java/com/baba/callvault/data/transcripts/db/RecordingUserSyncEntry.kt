/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.transcripts.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * The ledger of what the user marked on a recording (star, tags, merge manifest) and whether the `.json` sidecar
 * beside the recording already says so (BabApps #431).
 *
 * One row per name that has ever carried user data. [rev] bumps on every user change, in the SAME transaction as the
 * favourite or tag write; [sidecarRev] is the revision the sidecar was last written at. `sidecarRev < rev` means the DB
 * holds a change the sidecar has not received: the DB wins and the sidecar is rewritten. In transcripts.db (not the
 * catalog) so the ledger travels with the stars on a phone move.
 */
@Entity(tableName = "recording_user_sync")
data class RecordingUserSyncEntry(
    @PrimaryKey val displayName: String,
    /** [com.baba.callvault.data.recordings.FileFingerprint.contentKey] of the file, or null until it has been read. */
    val contentKey: String?,
    val rev: Long,
    val sidecarRev: Long,
    /** Class name of the last failure, never a message (it could carry a name or a path). */
    val lastError: String?,
    val updatedMs: Long,
    /** The user's own unstar is waiting to reach the sidecars. Only this lets a sidecar's star be cleared (BabApps #431 round 2). */
    @ColumnInfo(defaultValue = "0") val unstarIntent: Boolean = false,
    /** The sidecar beside this call has not been compared with the database yet: the persisted reconcile queue. */
    @ColumnInfo(defaultValue = "0") val needsReconcile: Boolean = false,
    /**
     * Other writers' blocks already taken into the database, as `origin:rev:time` keys separated by spaces (the newest few). A
     * block listed here is never adopted again, so a tag removed here stays removed while another phone's older block is still on
     * a Drive this phone cannot write yet (round 3, N2).
     */
    @ColumnInfo(defaultValue = "''") val adoptedBlocks: String = "",
    /**
     * The revision at which the user last unstarred this call (0 = never). A block this install wrote at or before it describes a
     * star the user removed, so it must never bring the star back, in whichever folder it is still found (round 4, L3).
     */
    @ColumnInfo(defaultValue = "0") val unstarredRev: Long = 0L,
) {
    val isDirty: Boolean get() = sidecarRev < rev
}

@Dao
interface RecordingUserSyncDao {

    @Query("SELECT * FROM recording_user_sync WHERE displayName = :displayName")
    suspend fun find(displayName: String): RecordingUserSyncEntry?

    @Query("SELECT * FROM recording_user_sync")
    suspend fun all(): List<RecordingUserSyncEntry>

    /** Rows whose sidecar is behind, oldest change first. */
    @Query("SELECT * FROM recording_user_sync WHERE sidecarRev < rev ORDER BY updatedMs LIMIT :limit")
    suspend fun dirty(limit: Int): List<RecordingUserSyncEntry>

    @Query("SELECT displayName FROM recording_user_sync WHERE sidecarRev < rev")
    suspend fun dirtyNames(): List<String>

    @Query("SELECT COUNT(*) FROM recording_user_sync WHERE sidecarRev < rev")
    suspend fun dirtyCount(): Int

    @Query("INSERT OR IGNORE INTO recording_user_sync (displayName, contentKey, rev, sidecarRev, lastError, updatedMs) VALUES (:displayName, NULL, 0, 0, NULL, :nowMs)")
    suspend fun ensure(displayName: String, nowMs: Long)

    /** A name that carries user data the sidecar has never been told about (a merge output at backfill). */
    @Query("INSERT OR IGNORE INTO recording_user_sync (displayName, contentKey, rev, sidecarRev, lastError, updatedMs) VALUES (:displayName, NULL, 1, 0, NULL, :nowMs)")
    suspend fun ensureDirty(displayName: String, nowMs: Long)

    /** One more user change on [displayName]. Run [ensure] first, inside the same transaction. */
    @Query("UPDATE recording_user_sync SET rev = rev + 1, updatedMs = :nowMs WHERE displayName = :displayName")
    suspend fun bump(displayName: String, nowMs: Long)

    /**
     * The sidecar now says what the DB says at [rev]. Only moves forward, so a later change stays dirty; an unstar intent is
     * cleared only when this write carried the revision it was made at.
     */
    @Query(
        "UPDATE recording_user_sync SET sidecarRev = :rev, lastError = NULL, " +
            "unstarIntent = CASE WHEN rev <= :rev THEN 0 ELSE unstarIntent END WHERE displayName = :displayName AND sidecarRev < :rev"
    )
    suspend fun markWritten(displayName: String, rev: Long)

    /** The unstar just made is at the row's current revision: every block of ours at or below it is stale. Run after [bump]. */
    @Query("UPDATE recording_user_sync SET unstarredRev = rev WHERE displayName = :displayName")
    suspend fun markUnstarred(displayName: String)

    @Query("UPDATE recording_user_sync SET adoptedBlocks = :keys WHERE displayName = :displayName")
    suspend fun setAdoptedBlocks(displayName: String, keys: String)

    @Query("UPDATE recording_user_sync SET unstarIntent = :intent WHERE displayName = :displayName")
    suspend fun setUnstarIntent(displayName: String, intent: Boolean)

    /** Names whose unstar has not reached every sidecar yet: for them the database wins over a sidecar that still says starred. */
    @Query("SELECT displayName FROM recording_user_sync WHERE unstarIntent = 1")
    suspend fun intentNames(): List<String>

    // ---- the persisted reconcile queue

    @Query("INSERT OR IGNORE INTO recording_user_sync (displayName, contentKey, rev, sidecarRev, lastError, updatedMs, unstarIntent, needsReconcile) VALUES (:displayName, NULL, 0, 0, NULL, :nowMs, 0, 1)")
    suspend fun enqueueNew(displayName: String, nowMs: Long)

    @Query("UPDATE recording_user_sync SET needsReconcile = 1 WHERE displayName = :displayName")
    suspend fun flagReconcile(displayName: String)

    @Query("SELECT displayName FROM recording_user_sync WHERE needsReconcile = 1 ORDER BY displayName LIMIT :limit")
    suspend fun reconcilePending(limit: Int): List<String>

    @Query("SELECT displayName FROM recording_user_sync WHERE needsReconcile = 1")
    suspend fun reconcilePendingNames(): List<String>

    @Query("SELECT COUNT(*) FROM recording_user_sync WHERE needsReconcile = 1")
    suspend fun reconcilePendingCount(): Int

    @Query("UPDATE recording_user_sync SET needsReconcile = 0 WHERE displayName IN (:names)")
    suspend fun clearReconcile(names: List<String>)

    @Query("UPDATE recording_user_sync SET lastError = :error WHERE displayName = :displayName")
    suspend fun markError(displayName: String, error: String)

    @Query("UPDATE recording_user_sync SET contentKey = :contentKey WHERE displayName = :displayName")
    suspend fun setContentKey(displayName: String, contentKey: String)

    /** The sidecar was adopted as it is: the ledger takes its revision and is clean. */
    @Query("INSERT OR REPLACE INTO recording_user_sync (displayName, contentKey, rev, sidecarRev, lastError, updatedMs, unstarIntent, needsReconcile) VALUES (:displayName, :contentKey, :rev, :rev, NULL, :nowMs, 0, 0)")
    suspend fun adopt(displayName: String, contentKey: String?, rev: Long, nowMs: Long)

    /** Every name starred, tagged or merged that has no ledger row yet, as dirty rows (the backfill's one statement). */
    @Query(
        "INSERT OR IGNORE INTO recording_user_sync (displayName, contentKey, rev, sidecarRev, lastError, updatedMs) " +
            "SELECT displayName, NULL, 1, 0, NULL, :nowMs FROM (" +
            "SELECT displayName FROM recording_favourites UNION SELECT displayName FROM recording_tags)"
    )
    suspend fun seedFromMarked(nowMs: Long)

    @Query("UPDATE recording_user_sync SET displayName = :to WHERE displayName = :from")
    suspend fun rename(from: String, to: String)

    @Query("DELETE FROM recording_user_sync WHERE displayName = :displayName")
    suspend fun deleteFor(displayName: String)
}
