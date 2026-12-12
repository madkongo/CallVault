/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.AuthoredName
import com.baba.callvault.data.recordings.OwnPublishLedger
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin

/**
 * T5 of G16 §4.2 (#343, H1): is a file in the recording folder CallVault's own, someone else's, or unknown? Read ONCE per run
 * ([load]) and asked per file ([classOf]).
 *
 * - [Ownership.UNKNOWN]: origin UNKNOWN (an own write whose catalog row failed; the ledger named it), or no row while the own-publish
 *   ledger names the file. Copied to Drive, never moved or deleted. Checked FIRST, so no name signal can turn it into "own".
 * - [Ownership.OWN]: origin RECORDED, MERGED, RESCUED, WAITING, REPAIRED, LEGACY or CONFIRMED (the user said "mine", so its upload goes on whatever its name); a merge output; an authored name
 *   ([AuthoredName.isCallVaultName], which knows the recovered and "(repaired)" grammars). NOTE: this is deliberately NOT retention's rule
 *   ([RetentionPolicy.isOursToSweep]): LEGACY is ambiguous and a name proves nothing, so a LEGACY row or a FOUND row with a template-shaped
 *   name can read OWN here (uploaded without the "other audio" switch; phone copy removed in Drive-only mode after a proven Drive copy).
 *   Aligning it would stop uploads of a whole pre-2.5.2 library until the user confirms it, so it is a separate item (BabApps #157 round 2).
 * - [Ownership.FOREIGN]: everything else, FOUND and DRIVE_SEEN rows and files with no row included. A star, tag or sidecar is never
 *   a signal (r3 N6).
 */
enum class Ownership { OWN, FOREIGN, UNKNOWN }

class FileOwnership private constructor(
    private val origins: Map<String, RecordingOrigin>,
    private val mergedNames: Set<String>,
    private val template: String,
    private val ledger: Set<String>,
    private val markedDeleted: Set<String> = emptySet(),
    private val rows: Map<String, com.baba.callvault.data.recordings.db.RecordingEntry> = emptyMap(),
) {
    /** The catalog row of [name] as read at [load], or null. */
    fun entryOf(name: String): com.baba.callvault.data.recordings.db.RecordingEntry? = rows[name]

    /** Every row read at [load]. */
    val allRows: Collection<com.baba.callvault.data.recordings.db.RecordingEntry> get() = rows.values

    /** The user deleted this call's Drive copy (`driveGoneAt`, G16 §4.4): it is not uploaded again, in any mode. */
    fun isMarkedDeletedInDrive(name: String): Boolean = name in markedDeleted

    fun classOf(name: String): Ownership {
        val origin = origins[name]
        if (origin == RecordingOrigin.UNKNOWN) return Ownership.UNKNOWN
        if (origin == null) return if (OwnPublishLedger.hashOf(name) in ledger) Ownership.UNKNOWN else Ownership.FOREIGN
        if (origin.isOwnWriter || origin == RecordingOrigin.LEGACY || origin == RecordingOrigin.CONFIRMED) return Ownership.OWN
        if (name in mergedNames) return Ownership.OWN
        if (AuthoredName.isCallVaultName(name, template)) return Ownership.OWN
        return Ownership.FOREIGN
    }

    /** The origin of [name]'s row, or null when it has none. */
    fun originOf(name: String): RecordingOrigin? = origins[name]

    companion object {
        /**
         * Everything T5 needs, read once: every row's origin, the merge outputs, the template and the ledger. Null when the catalog
         * cannot be read (the sweep then stops before its walk: `sweep: catalog unreadable`). An unreadable ledger only means its
         * names are not UNKNOWN this run (they are then FOREIGN: not uploaded without the switch, never moved), the safe direction.
         */
        suspend fun load(context: Context): FileOwnership? {
            val rows = RecordingCatalog.allOrNull(context) ?: return null
            val merged = RecordingCatalog.mergedNamesOrNull(context) ?: return null
            return FileOwnership(
                origins = rows.associate { it.displayName to it.origin },
                mergedNames = merged,
                template = AppPreferences(context).getFileNameTemplate(),
                ledger = OwnPublishLedger.hashedNames(context).orEmpty(),
                markedDeleted = rows.filter { it.driveGoneAt != null }.mapTo(HashSet()) { it.displayName },
                rows = rows.associateBy { it.displayName },
            )
        }

        /**
         * T5 for ONE file, for the after-call copy's delete decision: reads only that row (and the merge outputs or the ledger when the
         * row alone does not decide). Anything unreadable is [Ownership.UNKNOWN], which keeps the device copy.
         */
        suspend fun classOfOne(context: Context, name: String): Ownership {
            val found = RecordingCatalog.findResult(context, name)
            if (found.isFailure) return Ownership.UNKNOWN
            val origin = found.getOrNull()?.origin
            if (origin != null && (origin.isOwnWriter || origin == RecordingOrigin.LEGACY || origin == RecordingOrigin.CONFIRMED)) return Ownership.OWN
            if (origin == RecordingOrigin.UNKNOWN) return Ownership.UNKNOWN
            val ledger = OwnPublishLedger.hashedNames(context) ?: return Ownership.UNKNOWN
            val merged = RecordingCatalog.mergedNamesOrNull(context) ?: return Ownership.UNKNOWN
            return of(if (origin != null) mapOf(name to origin) else emptyMap(), merged, AppPreferences(context).getFileNameTemplate(), ledger).classOf(name)
        }

        internal fun of(origins: Map<String, RecordingOrigin>, mergedNames: Set<String>, template: String, ledger: Set<String> = emptySet()) =
            FileOwnership(origins, mergedNames, template, ledger)
    }
}
