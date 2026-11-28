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
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * A recording the Immediate-mode catch-up keeps failing to copy to Drive (G16 §4.4, M5b). The row lives for one failure EPISODE: it is
 * created at the first catch-up attempt for the name and deleted when a Drive copy appears.
 *
 * @param attempts        catch-up enqueues so far in this episode.
 * @param nextAt          the earliest next catch-up enqueue (1, 3, 7, then 30 days after the last).
 * @param notifiedEpisode 0 while no give-up notice was posted in this episode; otherwise when it was posted. One row is one episode,
 *                        so "the notice differs from the current episode" reads as "is 0": at most one notice per name per episode.
 */
@Entity(tableName = "drive_catchup")
data class DriveCatchUpEntry(
    @PrimaryKey val displayName: String,
    val attempts: Int,
    val nextAt: Long,
    val notifiedEpisode: Long,
)

@Dao
interface DriveCatchUpDao {
    @Query("SELECT * FROM drive_catchup")
    suspend fun all(): List<DriveCatchUpEntry>

    @Query("SELECT * FROM drive_catchup WHERE displayName = :displayName LIMIT 1")
    suspend fun find(displayName: String): DriveCatchUpEntry?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: DriveCatchUpEntry)

    @Query("DELETE FROM drive_catchup WHERE displayName = :displayName")
    suspend fun delete(displayName: String): Int

    /** Takes the episode's one notice: 1 when this call is the first to claim it, 0 when it was already posted (or no row). */
    @Query("UPDATE drive_catchup SET notifiedEpisode = :at WHERE displayName = :displayName AND notifiedEpisode = 0")
    suspend fun claimNotice(displayName: String, at: Long): Int

    /** Rows whose name now has a Drive copy, or is no longer catalogued: their episode is over. */
    @Query(
        "DELETE FROM drive_catchup WHERE displayName NOT IN (SELECT displayName FROM recordings) " +
            "OR displayName IN (SELECT displayName FROM recordings WHERE driveUri IS NOT NULL)"
    )
    suspend fun pruneFinished(): Int
}
