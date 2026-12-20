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
 * What the clean-up sweep last read from one `.json` sidecar, so only a changed file is read again (BabApps #431).
 * A cache: losing it costs a re-read, never data.
 */
@Entity(tableName = "sidecar_cache")
data class SidecarCacheEntry(
    @PrimaryKey val docId: String,
    val lastModified: Long,
    val size: Long,
    /** Since #690 (rows whose [docId] starts with `k2:`): the block is MARKED, a star or any tag. */
    val starred: Boolean,
    val contentKey: String?,
    val tagsHash: Int,
)

@Dao
interface SidecarCacheDao {

    @Query("SELECT * FROM sidecar_cache")
    suspend fun all(): List<SidecarCacheEntry>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<SidecarCacheEntry>)

    @Query("DELETE FROM sidecar_cache WHERE docId IN (:ids)")
    suspend fun deleteIds(ids: List<String>)

    /**
     * Drops rows written by builds before #690 (D18): their `starred` column meant the star only, while this build stores
     * "marked" (a star or any tag) under ids that start with [com.baba.callvault.system.storage.DurableKeep.CACHE_PREFIX].
     */
    @Query("DELETE FROM sidecar_cache WHERE docId NOT LIKE 'k2:%'")
    suspend fun deleteUnversioned()

    @Query("DELETE FROM sidecar_cache")
    suspend fun clear()
}
