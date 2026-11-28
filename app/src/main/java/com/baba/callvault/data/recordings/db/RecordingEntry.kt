/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * One row of CallVault's own recordings catalog — the app's source of truth for the Home list.
 *
 * The catalog exists so CallVault never has to ask a cloud provider (Google Drive) "what files do you
 * have?", whose folder listing is cached and eventually-consistent (the cause of "phantom" recordings
 * and the Drive sync-error toast). Instead, every time CallVault writes or moves a recording it records
 * the resulting SAF document URIs here, and Home reads from this table — instant, offline, and immune
 * to a provider's stale listing.
 *
 * [displayName] is the natural key: CallVault's filename template embeds a millisecond timestamp, so a
 * name uniquely identifies a recording, and the device + Drive copies of the same recording share it.
 * That lets the copy/sweep workers upsert the Drive copy onto the same row by name.
 *
 * Call direction / date / number are intentionally NOT stored: they are derived from [displayName]
 * (the template encodes them), which keeps the row lean and makes importing pre-existing files trivial.
 *
 * @param displayName     The recording's file name including extension (primary key).
 * @param localUri        The device-folder copy's content URI string, or null if there is no local copy
 *                        (DRIVE-only mode after sync, or the local copy was deleted).
 * @param driveUri        The Drive-folder copy's content URI string, or null if not (yet) synced.
 * @param localSizeBytes  Size of the device copy in bytes, or null when there is no device copy.
 * @param driveSizeBytes  Size of the Drive copy in bytes, or null when there is no Drive copy.
 * @param lastModified    Best-known last-modified / creation epoch millis, used for newest-first sort.
 * @param durationSeconds Length of the audio, read once off the file and remembered, or null while it
 *                        has never been read. Cached because reading it costs a SAF file-descriptor
 *                        open plus a MediaExtractor per recording, and Home used to pay that for
 *                        EVERY recording the call log could not answer for, on EVERY list load.
 */
@Entity(tableName = "recordings")
data class RecordingEntry(
    @PrimaryKey val displayName: String,
    val localUri: String? = null,
    val driveUri: String? = null,
    val localSizeBytes: Long? = null,
    val driveSizeBytes: Long? = null,
    val lastModified: Long = 0L,
    val durationSeconds: Long? = null,
    /** [FileFingerprint.encode] of the device copy, or null until it has been read (C100). */
    val fingerprint: String? = null,
    /**
     * The Drive copy still carries the recording's OLD name because it could not be renamed with the device copy (N2-003,
     * BabApps #431). The row keeps tracking that copy so it stays starred and is not forgotten; the next Drive sync
     * uploads the new name and removes the stale copy once the upload is proven.
     */
    @ColumnInfo(defaultValue = "0") val driveNameStale: Boolean = false,
    /**
     * When a presence pass with a complete Drive listing first found this row's Drive copy gone while its device copy is still here
     * (G16 §3.1). The Drive reference is KEPT: one reading proves nothing. Cleared when a listing shows the name again. Written only
     * by the presence pass.
     */
    val driveGoneFirstAt: Long? = null,
    /**
     * When a second listed GONE, at least 24 h after [driveGoneFirstAt], dropped the Drive reference: the user deleted the Drive
     * copy (G16 §4.4). Written only by the presence pass; read by G16-C (the catch-up and sweep skip, Settings "Upload again").
     */
    val driveGoneAt: Long? = null,
    /**
     * When a Drive listing first showed this name with a size equal to the device copy (G16 §4.3, M1a, the first of the two sightings).
     * Set by a listing with an equal size while null; cleared by a listing that shows the name absent or with a different size. A
     * Drive-only move needs it at least 24 h old AND a VERIFIED proof in the same run.
     */
    val driveSeenEqualAt: Long? = null,
    /**
     * Who put the file in the folder (G16 §4.2, H1). Deliberately no Kotlin default: every construction states it (OriginRequiredTest).
     * The SQL default `'LEGACY'` exists only for the rows the v9 migration found.
     */
    @ColumnInfo(defaultValue = "'LEGACY'") val origin: RecordingOrigin,
    /**
     * Strong evidence that the Drive copy at [driveEvidenceUri] holds [driveEvidenceSize] bytes of THIS recording (Q36, round 4):
     * [driveEvidenceKind] UPLOAD (our own upload, its size confirmed by Drive at upload time; SAF exposes no checksum) or PROOF (a
     * VERIFIED move or copy proof, MSG_VERIFY per PROOF_MODE). A size from a folder listing never sets it. Retention and the size cap
     * delete a phone copy only while it matches the row's current Drive copy, plus a same-run metadata check by URI.
     */
    val driveEvidenceUri: String? = null,
    val driveEvidenceSize: Long? = null,
    val driveEvidenceKind: String? = null,
    /** Round 4b: the Drive document's lastModified when the UPLOAD evidence was taken (read from the provider after the stream closed). */
    val driveEvidenceMtime: Long? = null,
)
