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
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * A queued call has been checked in this folder (BabApps #431 round 4). The folder is keyed by its URI, so a reconnected DIFFERENT
 * folder starts unchecked. A call leaves the reconcile queue when every CONFIGURED folder has a row; the rows then go.
 */
@Entity(tableName = "reconcile_folder_checks", primaryKeys = ["displayName", "folderUri"])
data class ReconcileFolderCheck(val displayName: String, val folderUri: String)

/**
 * How reachable one configured folder has been, kept by the app's own attempts (BabApps #431 round 4). No row = healthy.
 * [notifiedFirstFailureMs] is the dedupe key of the "clean-up is paused" notice: the episode (its first failure) already announced.
 */
@Entity(tableName = "folder_health")
data class FolderHealthEntry(
    @PrimaryKey val folderUri: String,
    val firstFailureMs: Long,
    val lastAttemptMs: Long,
    /** Attempts at least [com.baba.callvault.data.userdata.FolderHealthRules.MIN_SPACING_MS] apart since the first failure. */
    val countedAttempts: Int,
    val lastCountedMs: Long,
    /** A cause that does not heal by waiting: the grant is gone, or the folder no longer exists. */
    val persistentCause: Boolean,
    val notifiedFirstFailureMs: Long,
)

@Dao
interface FolderStateDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertChecks(rows: List<ReconcileFolderCheck>)

    @Query("SELECT * FROM reconcile_folder_checks")
    suspend fun allChecks(): List<ReconcileFolderCheck>

    @Query("SELECT displayName FROM reconcile_folder_checks WHERE folderUri = :folderUri")
    suspend fun checkedNames(folderUri: String): List<String>

    @Query("DELETE FROM reconcile_folder_checks WHERE displayName IN (:names)")
    suspend fun clearChecks(names: List<String>)

    /** Queued calls not yet checked in [folderUri]: the calls whose clean-up that folder holds back. */
    @Query(
        "SELECT COUNT(*) FROM recording_user_sync WHERE needsReconcile = 1 AND displayName NOT IN " +
            "(SELECT displayName FROM reconcile_folder_checks WHERE folderUri = :folderUri)"
    )
    suspend fun openCount(folderUri: String): Int

    /** Check rows of calls that are no longer queued (finished, or deleted): nothing reads them. */
    @Query("DELETE FROM reconcile_folder_checks WHERE displayName NOT IN (SELECT displayName FROM recording_user_sync WHERE needsReconcile = 1)")
    suspend fun purgeSettledChecks()

    @Query("SELECT * FROM folder_health")
    suspend fun allHealth(): List<FolderHealthEntry>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putHealth(row: FolderHealthEntry)

    @Query("DELETE FROM folder_health WHERE folderUri = :folderUri")
    suspend fun deleteHealth(folderUri: String)

    @Query("UPDATE folder_health SET notifiedFirstFailureMs = :episode WHERE folderUri = :folderUri")
    suspend fun markNotified(folderUri: String, episode: Long)
}
