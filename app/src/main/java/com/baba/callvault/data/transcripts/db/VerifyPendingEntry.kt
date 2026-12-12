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

/**
 * A finished transcript whose recording could not be confirmed present when it was stored (G10 §2.2, H7).
 *
 * It describes this database, so it lives in it and cannot outlive it (§0b Q7). [runId] is the storing run's persisted
 * random id (r2 L1) and [updatedAt] the `transcripts.updatedAt` that run wrote: a settle undoes rows only while both still
 * match, so a later run's rows are never touched. [requestSeq] is the delete-stamp sequence of that run's request, so a
 * stamp written after it undoes it too (§2.2 step 4).
 */
@Entity(tableName = "verify_pending", primaryKeys = ["displayName", "runId"])
data class VerifyPendingEntry(
    val displayName: String,
    val runId: Long,
    val updatedAt: Long,
    val requestSeq: Long,
)

@Dao
interface VerifyPendingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: VerifyPendingEntry)

    @Query("SELECT * FROM verify_pending")
    suspend fun all(): List<VerifyPendingEntry>

    @Query("DELETE FROM verify_pending WHERE displayName = :displayName AND runId = :runId")
    suspend fun clear(displayName: String, runId: Long)

    @Query("DELETE FROM verify_pending WHERE displayName = :displayName")
    suspend fun deleteFor(displayName: String)
}
