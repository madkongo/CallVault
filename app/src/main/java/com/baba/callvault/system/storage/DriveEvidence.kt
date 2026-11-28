/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.utils.runCatchingSuspend

/**
 * Strong evidence for a Drive copy (Q36, round 4): the only grounds on which retention or the size cap may take a phone copy away.
 * A size from a folder listing never counts.
 */
object DriveEvidence {
    /** Our own upload; Drive reported the full size right after it (the only confirmation SAF gives: it exposes no checksum). */
    const val UPLOAD = "UPLOAD"

    /** A VERIFIED proof (MSG_VERIFY per PROOF_MODE: whole-file hash, or G01's first+last 64 KB key). */
    const val PROOF = "PROOF"

    /**
     * Whether an UPLOAD (size confirmed at upload time, no checksum) counts as strong. The coordinator's rule asks for a size AND a
     * checksum; SAF gives no checksum, so this is the one place to turn it off (then only PROOF counts). See rf-g16c-r2.md Round 4.
     */
    const val UPLOAD_COUNTS = true

    /** Whether [entry]'s CURRENT Drive copy is backed by strong evidence for the device copy's size. */
    fun isStrong(entry: RecordingEntry): Boolean {
        val local = entry.localSizeBytes ?: return false
        val kindOk = entry.driveEvidenceKind == PROOF || (UPLOAD_COUNTS && entry.driveEvidenceKind == UPLOAD)
        // An UPLOAD also needs the document's lastModified from that moment (round 4b), so a later change can be seen.
        // Round 5 (L1): both kinds hold the document's lastModified, so the same-run check compares size AND lastModified.
        val mtimeOk = (entry.driveEvidenceMtime ?: 0L) > 0L
        return kindOk && mtimeOk && entry.driveUri != null && entry.driveEvidenceUri == entry.driveUri && entry.driveEvidenceSize == local && local > 0L
    }

    /**
     * Records evidence for [driveUri] (after markDrive stamped it). Never throws. An UPLOAD is recorded only when [providerSize] (re-queried
     * from the provider AFTER the output stream closed, never the bytes written) equals [localSize] and [providerMtime] is known (round 4b).
     */
    suspend fun record(context: Context, name: String, driveUri: Uri, localSize: Long, kind: String, providerSize: Long = localSize, providerMtime: Long = -1L) {
        if (localSize <= 0L || providerSize != localSize) return
        if (providerMtime <= 0L) return
        runCatchingSuspend {
            RecordingDatabase.get(context).recordingDao().setDriveEvidence(name, driveUri.toString(), localSize, kind, providerMtime.takeIf { it > 0L })
        }
    }
}
