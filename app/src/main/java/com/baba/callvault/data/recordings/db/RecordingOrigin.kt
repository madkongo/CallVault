/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings.db

import androidx.room.TypeConverter

/**
 * Who put a catalogued file in the folder (G16 §4.2, #343, H1). Every row-creating path writes one; there is no Kotlin default, and
 * only the v9 migration ever produces [LEGACY] (the rows that existed before the column), apart from one case: a part an un-merge
 * restores from a manifest written before schema v10, which recorded no origin for its parts (BabApps #582).
 *
 * - The five writer origins ([RECORDED], [MERGED], [RESCUED], [WAITING], [REPAIRED]) are "own": CallVault published the document.
 * - [IMPORTED]: the user's own audio brought in by the import; never goes to the cloud ([com.baba.callvault.system.storage.CloudCopyPolicy.mayGoToCloud]).
 * - [FOUND] (the device rescan or seed found it) and [DRIVE_SEEN] (first seen in the Drive folder): no proof that CallVault wrote it.
 * - [LEGACY] is AMBIGUOUS: before v9 the rescan and the first-run seed catalogued every audio file in the folder, other apps' included
 *   (BabApps #157), so a LEGACY row proves nothing about who wrote the file.
 * - [CONFIRMED]: the USER said "this file is mine" (BabApps #157). NOTHING writes it in 2.5.3: the storage review that did was moved to #594
 *   for 2.6. It is still READ (retention treats it like an own recording, the merge keeps it, the trash catalogue decodes it), so a row a
 *   later build writes is understood. Not an own writer ([isOwnWriter] is false).
 * - [UNKNOWN]: an own writer's catalog write failed and the own-publish ledger names it; copied to Drive, never moved or deleted.
 *
 * Stored as the constant's name. A name this build does not know (a newer build's value read after a downgrade, which RollbackFloor
 * forbids anyway) reads as [UNKNOWN]: never moved, never deleted.
 */
enum class RecordingOrigin {
    RECORDED, MERGED, RESCUED, WAITING, REPAIRED, IMPORTED, FOUND, DRIVE_SEEN, UNKNOWN, LEGACY, CONFIRMED;

    /** One of the five origins a CallVault writer sets with its own publish URI. */
    val isOwnWriter: Boolean get() = this in OWN_WRITERS

    /** What [merge] did, for the caller's always-on line. */
    enum class MergeOutcome { SET, KEPT, CONFLICT }

    companion object {
        private val OWN_WRITERS = setOf(RECORDED, MERGED, RESCUED, WAITING, REPAIRED)

        /**
         * The merge rule (G16 §4.2, binding): the origin a row ends with when a writer reports [incoming] for a row that has [existing]
         * (null: no row yet) and whose device copy is [existingLocalUri]. [provenUri] is the URI the writer's own publish returned.
         *
         * - A writer origin (the five own ones, and [IMPORTED]) replaces FOUND, DRIVE_SEEN, UNKNOWN, LEGACY or another writer origin
         *   only on proof that this writer wrote this document: [provenUri] is set and the row's device copy is unknown or that very URI.
         *   Otherwise the origin is kept and the outcome is [MergeOutcome.CONFLICT].
         * - FOUND and DRIVE_SEEN never change an existing origin.
         * - UNKNOWN replaces only FOUND.
         * - LEGACY is never an incoming value (only the migration writes it); it changes nothing.
         *
         * A star, a tag or a sidecar is never an input here (r3 N6): only a writer's publish URI is proof of authorship.
         */
        fun merge(existing: RecordingOrigin?, existingLocalUri: String?, incoming: RecordingOrigin, provenUri: String?): Pair<RecordingOrigin, MergeOutcome> {
            if (existing == null) return incoming to MergeOutcome.SET
            if (existing == incoming) return existing to MergeOutcome.KEPT
            return when (incoming) {
                FOUND, DRIVE_SEEN, LEGACY, CONFIRMED -> existing to MergeOutcome.KEPT
                UNKNOWN -> if (existing == FOUND) UNKNOWN to MergeOutcome.SET else existing to MergeOutcome.KEPT
                RECORDED, MERGED, RESCUED, WAITING, REPAIRED, IMPORTED ->
                    if (provenUri != null && (existingLocalUri == null || existingLocalUri == provenUri)) incoming to MergeOutcome.SET
                    else existing to MergeOutcome.CONFLICT
            }
        }

        /** The stored value of [name]; an unknown or empty value is [UNKNOWN] (never moved, never deleted). */
        fun fromStored(name: String?): RecordingOrigin = entries.firstOrNull { it.name == name } ?: UNKNOWN
    }
}

/** Room's mapping of [RecordingOrigin] to its TEXT column. */
class RecordingOriginConverter {
    @TypeConverter
    fun toStored(origin: RecordingOrigin): String = origin.name

    @TypeConverter
    fun fromStored(value: String?): RecordingOrigin = RecordingOrigin.fromStored(value)
}
