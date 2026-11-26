/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.recordings.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * A recording the user deleted whose clean-up has not finished (BabApps #258). Written BEFORE any file is deleted and
 * removed when the cascade has run, so a process death mid-delete is completed as a user delete instead of being read
 * by the next rescan as "the file vanished" and parked.
 */
@Entity(tableName = "pending_user_deletes")
data class PendingUserDeleteEntry(
    @PrimaryKey val displayName: String,
    val createdMs: Long,
    /**
     * WHAT the user chose. Empty: the whole recording (every copy, then its data). Otherwise the exact copies, one `uri<TAB>size` per line,
     * and nothing else: a single-copy delete that is refused or interrupted is finished as that copy only, never as a
     * whole-call delete (round 3, C1).
     */
    @ColumnInfo(defaultValue = "''") val copyUris: String = "",
)

@Dao
interface PendingUserDeleteDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entries: List<PendingUserDeleteEntry>)

    @Query("SELECT displayName FROM pending_user_deletes")
    suspend fun names(): List<String>

    @Query("SELECT * FROM pending_user_deletes WHERE displayName = :displayName")
    suspend fun find(displayName: String): PendingUserDeleteEntry?

    @Query("SELECT * FROM pending_user_deletes")
    suspend fun all(): List<PendingUserDeleteEntry>

    @Query("DELETE FROM pending_user_deletes WHERE displayName IN (:names)")
    suspend fun clear(names: List<String>)
}
