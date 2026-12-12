/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Data-access for the recordings catalog ([RecordingEntry]). All mutations are upserts/targeted updates
 * keyed by [RecordingEntry.displayName], so the post-call copy and the scheduled sweep can independently
 * stamp the Drive copy onto an existing local row without races. Suspend functions — call off the main
 * thread (Room enforces this).
 */
/** Just the copy state of one recording, for [RecordingDao.observeCopies]. */
data class RecordingCopies(
    val displayName: String,
    val localUri: String?,
    val driveUri: String?,
)

@Dao
interface RecordingDao {

    /**
     * Which copies each recording has, as a stream.
     *
     * Home reads the catalog once per pass, so a Drive copy stamped afterwards by the copy worker or
     * the sweep was invisible until the app was relaunched. This is the change signal that fixes
     * that: deliberately three columns rather than the whole row, because it exists to be compared
     * cheaply on every table write, not to render anything.
     */
    @Query("SELECT displayName, localUri, driveUri FROM recordings")
    fun observeCopies(): Flow<List<RecordingCopies>>

    /** All catalog rows, newest-first (the order Home renders). */
    @Query("SELECT * FROM recordings ORDER BY lastModified DESC, displayName DESC")
    suspend fun getAll(): List<RecordingEntry>

    /** Names ending in a sidecar extension (BabApps item 6). LIKE is case-insensitive for ASCII. */
    @Query("SELECT displayName FROM recordings WHERE displayName LIKE '%.md' OR displayName LIKE '%.json'")
    suspend fun sidecarNames(): List<String>

    /** Names of app-call recordings (`..._voip-<App>...`), for the one-time seed of the per-app list (G03-C, design §4.1). `_` escaped for LIKE. */
    @Query("SELECT displayName FROM recordings WHERE displayName LIKE '%\\_voip-%' ESCAPE '\\'")
    suspend fun voipNames(): List<String>

    @Query("SELECT COUNT(*) FROM recordings")
    suspend fun count(): Int

    /**
     * What the device copies use (G16 §5.1, T10): how many, the bytes recorded at save time, and how many have no size yet. Every row
     * with a device copy counts, a superseded original too: its file is still on the phone.
     */
    @Query("SELECT COUNT(*) AS calls, SUM(localSizeBytes) AS knownBytes, SUM(localSizeBytes IS NULL) AS unmeasured FROM recordings WHERE localUri IS NOT NULL")
    suspend fun localUsage(): LocalUsageRow

    @Query("SELECT * FROM recordings WHERE displayName = :displayName LIMIT 1")
    suspend fun findByName(displayName: String): RecordingEntry?

    /**
     * The row that holds [uri] as its device or Drive copy, if any. One query that reads at most one row, so deleting a
     * copy no longer reads the whole catalog (R47). No new index: that would be a schema change.
     */
    @Query("SELECT * FROM recordings WHERE localUri = :uri OR driveUri = :uri LIMIT 1")
    suspend fun findByUri(uri: String): RecordingEntry?

    /** Insert or replace a full row (used by record-finish and the one-time import). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: RecordingEntry)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<RecordingEntry>)

    /**
     * Stamp the Drive copy onto an existing row (post-call copy / scheduled sweep). No-op if absent.
     *
     * Writes only when something differs (R50): every write to the table wakes Home's catalog watcher, which
     * re-lists the whole library, so a sweep re-stamping thousands of unchanged rows cost minutes of CPU. `IS NOT`
     * compares NULLs as values. Returns how many rows changed.
     */
    @Query(
        "UPDATE recordings SET driveSeenEqualAt = CASE WHEN driveUri IS NOT :driveUri THEN NULL ELSE driveSeenEqualAt END, " +
            "driveUri = :driveUri, driveSizeBytes = :driveSizeBytes WHERE displayName = :displayName " +
            "AND (driveUri IS NOT :driveUri OR driveSizeBytes IS NOT :driveSizeBytes)"
    )
    // G16-C round 2 (L4): a NEW Drive copy (another URI) forgets the first sighting, which was about the old copy.
    suspend fun setDrive(displayName: String, driveUri: String, driveSizeBytes: Long?): Int

    /** Clear the local copy after a DRIVE-only sync deletes it on device. Writes only if a local copy is recorded (R50). */
    @Query(
        "UPDATE recordings SET localUri = NULL, localSizeBytes = NULL WHERE displayName = :displayName " +
            "AND (localUri IS NOT NULL OR localSizeBytes IS NOT NULL)"
    )
    suspend fun clearLocal(displayName: String): Int

    /** Clear the Drive copy (e.g. the Drive copy alone was deleted). */
    @Query("UPDATE recordings SET driveUri = NULL, driveSizeBytes = NULL WHERE displayName = :displayName")
    suspend fun clearDrive(displayName: String)

    /**
     * Forgets the stored Drive size of every row that has a device copy; returns how many it changed. Drive-only
     * rows keep theirs (retention never trusts them). See RecordingCatalog.forgetUnconfirmedDriveSizesOnce.
     */
    @Query("UPDATE recordings SET driveSizeBytes = NULL WHERE driveSizeBytes IS NOT NULL AND localUri IS NOT NULL")
    suspend fun clearDeviceRowDriveSizes(): Int

    /** Remembers the fingerprint of the device copy at [uri]; only while that is still the row's copy. */
    @Query("UPDATE recordings SET fingerprint = :fingerprint WHERE displayName = :displayName AND localUri = :uri")
    suspend fun setFingerprint(displayName: String, uri: String, fingerprint: String): Int

    /** Remembers the length read off the file, so it is never read twice. */
    @Query("UPDATE recordings SET durationSeconds = :durationSeconds WHERE displayName = :displayName")
    suspend fun setDuration(displayName: String, durationSeconds: Long): Int

    @Query("DELETE FROM recordings WHERE displayName = :displayName")
    suspend fun deleteByName(displayName: String)

    /**
     * The seed's insert (G16 §3.3): a row already catalogued under the name is KEPT as it is (insert-ignore), so a resumed or
     * repeated seed batch, or a seed after rows were written by a call, never overwrites anything. Returns the row ids, -1 for a
     * name that was already there.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSeed(entries: List<RecordingEntry>): List<Long>

    /** Which of [names] are catalogued (the seed queues only the others for the sidecar check). Callers pass at most a few hundred. */
    @Query("SELECT displayName FROM recordings WHERE displayName IN (:names)")
    suspend fun existingNames(names: List<String>): List<String>

    /**
     * The seed's Drive annotation of a row that has no Drive copy recorded (Both mode, or a row the seed did not insert): only where
     * `driveUri` is null, so a recorded Drive copy is never replaced. Returns how many rows changed.
     */
    @Query("UPDATE recordings SET driveUri = :driveUri, driveSizeBytes = :driveSizeBytes WHERE displayName = :displayName AND driveUri IS NULL")
    suspend fun annotateDriveIfAbsent(displayName: String, driveUri: String, driveSizeBytes: Long?): Int

    /** The first listed GONE (G16 §3.1): stamped only while [driveUri] is still the row's Drive copy and nothing is stamped yet. */
    @Query("UPDATE recordings SET driveGoneFirstAt = :at WHERE displayName = :displayName AND driveUri = :driveUri AND driveGoneFirstAt IS NULL")
    suspend fun setDriveGoneFirstAt(displayName: String, driveUri: String, at: Long): Int

    /** A listing shows the name again (or the copy answered PRESENT): the first GONE is forgotten. */
    @Query("UPDATE recordings SET driveGoneFirstAt = NULL WHERE displayName = :displayName AND driveGoneFirstAt IS NOT NULL")
    suspend fun clearDriveGoneFirstAt(displayName: String): Int

    /**
     * The second listed GONE, at least a day after the first (G16 §3.1, §4.4): the Drive reference [driveUri] is dropped and the row
     * is marked [at] in ONE statement, pinned to that reference and to a row that still has its device copy. Returns 0 when the
     * row changed since it was read (another copy, or no device copy any more), and then nothing is written.
     */
    @Query(
        "UPDATE recordings SET driveUri = NULL, driveSizeBytes = NULL, driveGoneAt = :at WHERE displayName = :displayName " +
            "AND driveUri = :driveUri AND localUri IS NOT NULL"
    )
    suspend fun dropDriveAsGone(displayName: String, driveUri: String, at: Long): Int

    /**
     * A Drive copy of [displayName] exists again (carry (b), rv-g16b L1(a)): both Drive-gone marks are dropped, so neither the sweep's
     * and catch-up's skip nor retention's doubt outlives the copy. Writes only when a mark is set (R50).
     */
    @Query("UPDATE recordings SET driveGoneAt = NULL, driveGoneFirstAt = NULL WHERE displayName = :displayName AND (driveGoneAt IS NOT NULL OR driveGoneFirstAt IS NOT NULL)")
    suspend fun clearDriveGoneMarks(displayName: String): Int

    /** "Upload again" (G16 §4.4), pinned to the snapshot shown: only rows marked at or before [snapshotAt] are cleared. Returns them. */
    @Query("SELECT displayName FROM recordings WHERE driveGoneAt IS NOT NULL AND driveGoneAt <= :snapshotAt")
    suspend fun markedDeletedUpTo(snapshotAt: Long): List<String>

    @Query("UPDATE recordings SET driveGoneAt = NULL, driveGoneFirstAt = NULL WHERE driveGoneAt IS NOT NULL AND driveGoneAt <= :snapshotAt")
    suspend fun clearMarkedDeletedUpTo(snapshotAt: Long): Int

    /** How many rows are marked deleted in Drive, for the Settings row. */
    @Query("SELECT COUNT(*) FROM recordings WHERE driveGoneAt IS NOT NULL")
    suspend fun markedDeletedCount(): Int

    /** The first equal sighting (G16 §4.3, M1a): set only where none is stored, so the oldest sighting stands. */
    @Query("UPDATE recordings SET driveSeenEqualAt = :at WHERE displayName IN (:names) AND driveSeenEqualAt IS NULL")
    suspend fun setSeenEqualIfNull(names: List<String>, at: Long): Int

    /** A listing showed the name absent or with another size (or a proof said DIFFERENT / GONE): the sighting is forgotten. */
    @Query("UPDATE recordings SET driveSeenEqualAt = NULL WHERE displayName IN (:names) AND driveSeenEqualAt IS NOT NULL")
    suspend fun clearSeenEqual(names: List<String>): Int

    /** Records strong evidence for the Drive copy [driveUri] (Q36, round 4), only while it is still the row's Drive copy. */
    @Query(
        "UPDATE recordings SET driveEvidenceUri = :driveUri, driveEvidenceSize = :size, driveEvidenceKind = :kind, driveEvidenceMtime = :mtime " +
            "WHERE displayName = :displayName AND driveUri = :driveUri"
    )
    suspend fun setDriveEvidence(displayName: String, driveUri: String, size: Long, kind: String, mtime: Long?): Int

    /** The Drive copy changed since its evidence was taken (round 4b): the evidence is dropped, so nothing relies on it any more. */
    @Query("UPDATE recordings SET driveEvidenceUri = NULL, driveEvidenceSize = NULL, driveEvidenceKind = NULL, driveEvidenceMtime = NULL WHERE displayName = :displayName")
    suspend fun clearDriveEvidence(displayName: String): Int

    /** Rows whose origin proves nothing about who wrote the file (BabApps #157): the storage review lists them. */
    @Query("SELECT * FROM recordings WHERE origin IN ('FOUND', 'DRIVE_SEEN', 'LEGACY') ORDER BY lastModified DESC, displayName DESC")
    suspend fun getUnprovenOrigin(): List<RecordingEntry>

    /**
     * The user's "these are mine" (BabApps #157): only a row still FOUND, DRIVE_SEEN or LEGACY becomes CONFIRMED, in this one statement, so a
     * row an own writer upgraded meanwhile (or the drain's UNKNOWN, or a row deleted) is never touched. Returns how many rows changed.
     */
    @Query("UPDATE recordings SET origin = 'CONFIRMED' WHERE displayName IN (:names) AND origin IN ('FOUND', 'DRIVE_SEEN', 'LEGACY')")
    suspend fun confirmMine(names: List<String>): Int

    @Query("UPDATE recordings SET origin = :origin WHERE displayName = :displayName AND origin IS NOT :origin")
    suspend fun setOrigin(displayName: String, origin: RecordingOrigin): Int

    /**
     * The one origin merge (G16 §4.2, H1): applies [RecordingOrigin.merge] to the row [displayName] for a writer reporting [incoming]
     * with [provenUri], the URI its own publish returned (null: no proof). Runs inside the caller's transaction when there is one, so
     * the read and the write see the same row. Returns what it did; null when there is no row (the caller inserts one with [incoming]).
     */
    @androidx.room.Transaction
    suspend fun mergeOrigin(displayName: String, incoming: RecordingOrigin, provenUri: String?): RecordingOrigin.MergeOutcome? {
        val row = findByName(displayName) ?: return null
        val (origin, outcome) = RecordingOrigin.merge(row.origin, row.localUri, incoming, provenUri)
        if (origin != row.origin) setOrigin(displayName, origin)
        return outcome
    }

    /** Drop rows whose every copy is gone (housekeeping after partial deletes). */
    @Query("DELETE FROM recordings WHERE localUri IS NULL AND driveUri IS NULL")
    suspend fun deleteEmpty()
}

/** [RecordingDao.localUsage]'s row. SUM over no rows is NULL, hence the nullable sums. */
data class LocalUsageRow(val calls: Int, val knownBytes: Long?, val unmeasured: Int?)
