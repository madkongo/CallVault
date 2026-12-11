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
 * Facts about the catalog itself, one row per [key] (G16 §3.3, H3). It lives in recordings.db on purpose: the user's set-aside of a newer
 * file (G17-C), a corrupt-database recreate, `pm clear` or a reinstall removes it together with the rows it describes, so no state can outlive
 * the catalog it is about. Today the only key is `seed_state` ([com.baba.callvault.data.recordings.CatalogSeed]).
 */
@Entity(tableName = "catalog_meta")
data class CatalogMetaEntry(
    @PrimaryKey val key: String,
    val value: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Dao
interface CatalogMetaDao {

    /** The value stored under [key], or null when there is no row (which callers read as "never written"). */
    @Query("SELECT value FROM catalog_meta WHERE `key` = :key LIMIT 1")
    suspend fun value(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entry: CatalogMetaEntry)

    /** The whole row for [key] (its value and when it was written), or null. */
    @Query("SELECT * FROM catalog_meta WHERE `key` = :key LIMIT 1")
    suspend fun entry(key: String): CatalogMetaEntry?

    /** Removes [key]: it then reads as never written (for the seed state, NONE). */
    @Query("DELETE FROM catalog_meta WHERE `key` = :key")
    suspend fun delete(key: String)
}
