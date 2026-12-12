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
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * A 2.5.1 recording in the user's folder that does not play and waits for its repair (G02-E2, design §4a, §5c): the queue of the
 * originals, on disk, never in a work request. Written by the one-time scan and by the player's "Repair it"; read by the serial
 * repair worker.
 *
 * [localUri] is the document the repair reads (the device copy the scan found, or the copy the user tapped in the player) and
 * [localSize] its size when it was found: a document of another size is not the one that was found and is never read as it.
 * [state] is `pending`, `failed:<REASON>` (the card offers Try again) or `kept_both` (the data could not be moved; the user has
 * seen it). [repairId] names the private copy and its note in `filesDir/repair/originals`. [userAsked] is the player's tap: the
 * user's consent to read a document that is not on this device (the scan never queues one).
 */
@Entity(tableName = "repair_pending")
data class RepairPendingEntry(
    @PrimaryKey val originalName: String,
    val localUri: String,
    val localSize: Long,
    val foundAt: Long,
    val attempts: Int = 0,
    val stops: Int = 0,
    val callCancels: Int = 0,
    val state: String = PENDING,
    val repairId: String? = null,
    val userAsked: Boolean = false,
) {
    companion object {
        const val PENDING = "pending"
        const val FAILED_PREFIX = "failed:"
        const val KEPT_BOTH = "kept_both"
    }
}

/**
 * A 2.5.1 original that a "(repaired)" copy now stands for (G02-E2, design §5c step 6). The library list and the user sidecar leave
 * [originalName] out; its catalog row stays, so the rescan knows the file and never re-adds it. The original's copies are kept by
 * their stored identity ([originalLocalUri] + [originalLocalSize], [originalDriveUri] + [originalDriveSize]) and go only through
 * the user's "Delete the unplayable original". [confirmed] is the user's "Sounds right"; [partial] says part of the audio could
 * not be read.
 */
@Entity(tableName = "repair_superseded")
data class RepairSupersededEntry(
    @PrimaryKey val originalName: String,
    val originalLocalUri: String?,
    val originalLocalSize: Long?,
    val originalDriveUri: String?,
    val originalDriveSize: Long?,
    val repairedName: String,
    val repairId: String,
    val confirmed: Boolean = false,
    val at: Long,
    val partial: Boolean = false,
)

/**
 * The one-time scan of the catalog for 2.5.1 cut-off files (one row, id 1), in this database, with the rows it describes.
 * [completedAt]: set once a whole pass ran with nothing UNKNOWN; then the scan never runs again. [cursor]: the last catalog name a
 * run checked, in name order, so a library with more than one run's worth of eligible rows still completes over several runs
 * (Kotlin review LOW 2). [passHadUnknown]: this pass skipped a row it could not read, so reaching the end starts a new pass instead of
 * completing. [restarts]: how many passes were started over because of such rows; at most three in total (review E2r2-1), after which
 * the scan completes and [skipped] keeps the rows it never could read, one `reason<TAB>name` per line (private; never logged by name).
 */
@Entity(tableName = "repair_scan_state")
data class RepairScanStateEntry(
    @PrimaryKey val id: Int = 1,
    val completedAt: Long? = null,
    val cursor: String? = null,
    val passHadUnknown: Boolean = false,
    val restarts: Int = 0,
    val skipped: String = "",
)

@Dao
interface RepairDao {
    @Query("SELECT * FROM repair_pending ORDER BY foundAt ASC, originalName ASC")
    suspend fun allPending(): List<RepairPendingEntry>

    @Query("SELECT * FROM repair_pending WHERE originalName = :name LIMIT 1")
    suspend fun findPending(name: String): RepairPendingEntry?

    /** A name already queued keeps its row (and its attempts): the scan and the player never reset one. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPendingIfAbsent(entry: RepairPendingEntry): Long

    @Upsert
    suspend fun upsertPending(entry: RepairPendingEntry)

    @Query("DELETE FROM repair_pending WHERE originalName = :name")
    suspend fun deletePending(name: String)

    @Query("SELECT * FROM repair_superseded WHERE originalName = :name LIMIT 1")
    suspend fun findSuperseded(name: String): RepairSupersededEntry?

    @Query("SELECT * FROM repair_superseded ORDER BY at ASC")
    suspend fun allSuperseded(): List<RepairSupersededEntry>

    @Query("SELECT originalName FROM repair_superseded")
    suspend fun supersededNames(): List<String>

    @Query("SELECT originalName FROM repair_superseded")
    fun observeSupersededNames(): Flow<List<String>>

    /** An upsert: a resumed repair writes the same row again. */
    @Upsert
    suspend fun upsertSuperseded(entry: RepairSupersededEntry)

    @Query("UPDATE repair_superseded SET confirmed = 1 WHERE originalName = :name")
    suspend fun confirm(name: String): Int

    @Query("DELETE FROM repair_superseded WHERE originalName = :name")
    suspend fun deleteSuperseded(name: String)

    @Query("SELECT completedAt FROM repair_scan_state WHERE id = 1")
    suspend fun scanCompletedAt(): Long?

    @Query("SELECT * FROM repair_scan_state WHERE id = 1")
    suspend fun scanState(): RepairScanStateEntry?

    @Upsert
    suspend fun setScanState(entry: RepairScanStateEntry)
}
