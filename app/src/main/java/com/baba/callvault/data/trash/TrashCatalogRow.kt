/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import org.json.JSONObject

/**
 * The dropped recordings.db catalog row, kept in [com.baba.callvault.data.transcripts.db.TrashEntry.catalogJson] so a restore puts it
 * back as it was (#539 part A). Every column of [RecordingEntry] is written; a key missing on read (an older JSON) reads as the
 * column's own default. A JSON this build cannot read is null: the restore then rebuilds the row from the entry's copies alone.
 */
internal object TrashCatalogRow {

    private const val VERSION = 1

    fun encode(row: RecordingEntry): String = JSONObject().apply {
        put("v", VERSION)
        put("displayName", row.displayName)
        putOpt("localUri", row.localUri)
        putOpt("driveUri", row.driveUri)
        putOpt("localSizeBytes", row.localSizeBytes)
        putOpt("driveSizeBytes", row.driveSizeBytes)
        put("lastModified", row.lastModified)
        putOpt("durationSeconds", row.durationSeconds)
        putOpt("fingerprint", row.fingerprint)
        put("driveNameStale", row.driveNameStale)
        putOpt("driveGoneFirstAt", row.driveGoneFirstAt)
        putOpt("driveGoneAt", row.driveGoneAt)
        putOpt("driveSeenEqualAt", row.driveSeenEqualAt)
        put("origin", row.origin.name)
        putOpt("driveEvidenceUri", row.driveEvidenceUri)
        putOpt("driveEvidenceSize", row.driveEvidenceSize)
        putOpt("driveEvidenceKind", row.driveEvidenceKind)
        putOpt("driveEvidenceMtime", row.driveEvidenceMtime)
    }.toString()

    fun decode(json: String?): RecordingEntry? = json?.let {
        runCatching {
            val o = JSONObject(it)
            RecordingEntry(
                displayName = o.getString("displayName"),
                localUri = o.str("localUri"),
                driveUri = o.str("driveUri"),
                localSizeBytes = o.long("localSizeBytes"),
                driveSizeBytes = o.long("driveSizeBytes"),
                lastModified = o.optLong("lastModified", 0L),
                durationSeconds = o.long("durationSeconds"),
                fingerprint = o.str("fingerprint"),
                driveNameStale = o.optBoolean("driveNameStale", false),
                driveGoneFirstAt = o.long("driveGoneFirstAt"),
                driveGoneAt = o.long("driveGoneAt"),
                driveSeenEqualAt = o.long("driveSeenEqualAt"),
                // A missing or unknown origin reads as UNKNOWN, as RecordingOrigin.fromStored does: never swept, never moved (BabApps #157).
                origin = RecordingOrigin.fromStored(o.optString("origin").takeIf { v -> v.isNotEmpty() }),
                driveEvidenceUri = o.str("driveEvidenceUri"),
                driveEvidenceSize = o.long("driveEvidenceSize"),
                driveEvidenceKind = o.str("driveEvidenceKind"),
                driveEvidenceMtime = o.long("driveEvidenceMtime"),
            )
        }.getOrNull()
    }

    private fun JSONObject.str(key: String): String? = if (has(key) && !isNull(key)) getString(key) else null

    private fun JSONObject.long(key: String): Long? = if (has(key) && !isNull(key)) getLong(key) else null
}
