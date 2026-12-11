/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * A Drive copy that keeps giving no answer (G16 §3.1, M4): UNKNOWN or TIMEOUT [unknownCount] times in a row. From the third, it is
 * not asked again before [nextAt] (7 days, doubling, at most 30). Any definite answer (GONE or PRESENT) deletes the row; a row
 * for a name no longer in the catalog is pruned by the next pass. [kind] is `PRESENCE` (the presence pass) or `PROOF` (G16-C's move
 * proof), so one name can back off for each separately.
 */
@Entity(tableName = "drive_check_backoff", primaryKeys = ["displayName", "kind"])
data class DriveCheckBackoffEntry(
    val displayName: String,
    val kind: String,
    val unknownCount: Int,
    val nextAt: Long,
)

@Dao
interface DriveCheckBackoffDao {

    @Query("SELECT * FROM drive_check_backoff WHERE kind = :kind")
    suspend fun all(kind: String): List<DriveCheckBackoffEntry>

    @Query("SELECT * FROM drive_check_backoff WHERE displayName = :displayName AND kind = :kind LIMIT 1")
    suspend fun find(displayName: String, kind: String): DriveCheckBackoffEntry?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: DriveCheckBackoffEntry)

    @Query("DELETE FROM drive_check_backoff WHERE displayName = :displayName AND kind = :kind")
    suspend fun delete(displayName: String, kind: String)

    /** Drops the rows of names that are no longer catalogued; returns how many. */
    @Query("DELETE FROM drive_check_backoff WHERE kind = :kind AND displayName NOT IN (SELECT displayName FROM recordings)")
    suspend fun pruneUncatalogued(kind: String): Int

    /** How many rows of [kind] are waiting (in back-off) at [now]. */
    @Query("SELECT COUNT(*) FROM drive_check_backoff WHERE kind = :kind AND nextAt > :now")
    suspend fun waitingCount(kind: String, now: Long): Int
}
